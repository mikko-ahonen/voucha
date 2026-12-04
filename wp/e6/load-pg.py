#!/usr/bin/env python3
"""E6: copy the bed's MariaDB database into the embedded PostgreSQL with a mechanical schema mapping.

Reads column definitions from information_schema, maps MySQL types to PostgreSQL ones, creates the tables
with their primary keys and unique indexes, dumps each table with mariadb-dump --tab (MySQL's LOAD DATA text
format, which is PostgreSQL's COPY text format for the characters WordPress stores), and COPYs it in. Zero
dates, which PostgreSQL rejects, become 0001-01-01 and are counted: they are the first emulation class."""
import os, re, subprocess, sys
B = '/src/tmp/wpbed'; DUMP = f'{B}/run/pgdump'
MC = [f'{B}/mariadb/bin/mariadb', f'--socket={B}/run/mariadb.sock', '-uroot', '--skip-column-names', '--batch', '--raw']
PG = [f'{B}/php-bulk/php', '/src/wp/bed/pgsql.php']
def my(sql): return subprocess.run(MC + ['wordpress', '-e', sql], capture_output=True, text=True).stdout.rstrip('\n')
def pg(*sqls):
    r = subprocess.run(PG + list(sqls), capture_output=True, text=True)
    if r.returncode: print(r.stderr.strip()[:300]); return None
    return r.stdout
def pgtype(data_type, column_type, prec, scale, extra):
    t = data_type.lower(); ct = column_type.lower()
    if t in ('bigint', 'int', 'mediumint', 'smallint', 'tinyint'):
        base = 'bigint' if t == 'bigint' or 'unsigned' in ct and t == 'int' else ('integer' if t in ('int', 'mediumint') else 'smallint')
        return base
    # CHAR becomes VARCHAR for the same reason the translator maps it that way: MySQL strips a CHAR's
    # trailing padding on retrieval and PostgreSQL's character(n) hands it back. A migrated session key
    # read back as '1' followed by 31 spaces matches nothing. The declared type is kept in the column
    # comment below, so SHOW FULL COLUMNS still answers char(32).
    if t in ('varchar', 'char'): m = re.search(r'\((\d+)\)', ct); return f"varchar({m.group(1)})" if m else 'text'
    if t in ('text', 'tinytext', 'mediumtext', 'longtext', 'enum', 'set', 'json'): return 'text'
    if t in ('datetime', 'timestamp'): return 'timestamp'
    if t == 'date': return 'date'
    if t == 'time': return 'time'
    if t == 'decimal': return f'numeric({prec},{scale})'
    if t in ('double', 'float'): return 'double precision'
    if t in ('blob', 'tinyblob', 'mediumblob', 'longblob', 'varbinary', 'binary'): return 'bytea'
    if t == 'bit': return 'smallint'
    return 'text'

# pgcrypto: a plugin that encrypts its own column calls MySQL's AES_ENCRYPT, which the driver translates
# into pgcrypto's encrypt(). Without the extension that plugin's configuration cannot be read at all.
pg('CREATE EXTENSION IF NOT EXISTS pgcrypto')

def dump_rows(data: bytes):
    """The rows of a tab-separated dump. A value that holds a newline is written as a backslash and a real
    newline, so a row can span several lines and splitting on the newline alone cuts a row in half."""
    rows = []
    buf = b''
    for line in data.split(b'\n'):
        buf = line if buf == b'' else buf + b'\n' + line
        trailing = len(buf) - len(buf.rstrip(b'\\'))
        if trailing % 2 == 1:
            continue                      # the backslash escapes the newline: the row continues
        rows.append(buf); buf = b''
    if buf != b'':
        rows.append(buf)
    return rows


def unescape_tab(cell: bytes) -> bytes:
    """Undo the escaping MariaDB's tab-separated dump applies, so the bytes can be re-encoded as hex."""
    out = bytearray(); i = 0
    while i < len(cell):
        c = cell[i:i+1]
        if c == b'\\' and i + 1 < len(cell):
            nxt = cell[i+1:i+2]
            out += {b'n': b'\n', b't': b'\t', b'r': b'\r', b'0': b'\x00', b'\\': b'\\'}.get(nxt, nxt)
            i += 2; continue
        out += c; i += 1
    return bytes(out)

tables = my("SHOW TABLES").split()
NUL_SENTINEL = b'\\x01NUL\\x01'   # reversible stand-in for a NUL byte, reversed by the driver on read
zero_dates = 0; loaded = 0; nul_rows = 0; failed = []
os.makedirs(DUMP, exist_ok=True)
for t in tables:
    cols = [l.split('\t') for l in my(f"SELECT column_name, data_type, column_type, is_nullable, IFNULL(numeric_precision,0), IFNULL(numeric_scale,0), extra, IFNULL(column_default,'@@NODEF@@') FROM information_schema.columns WHERE table_schema='wordpress' AND table_name='{t}' ORDER BY ordinal_position").splitlines()]
    pk = my(f"SELECT column_name FROM information_schema.key_column_usage WHERE table_schema='wordpress' AND table_name='{t}' AND constraint_name='PRIMARY' ORDER BY ordinal_position").split()
    defs = []
    # MySQL identifiers are case-insensitive and WordPress mixes ID and id; the columns are created lower-case
    # and the replay folds quoted identifiers the same way (the third emulation class: identifier case).
    origcase = {c[0].lower(): c[0] for c in cols}
    cols = [[c[0].lower()] + c[1:] for c in cols]; pk = [c.lower() for c in pk]
    for name, dt, ct, nullable, prec, scale, extra, dflt in cols:
        d = f'"{name}" {pgtype(dt, ct, prec, scale, extra)}'
        pgt = pgtype(dt, ct, prec, scale, extra)
        if 'auto_increment' in extra.lower(): d += ' GENERATED BY DEFAULT AS IDENTITY'
        elif dflt != '@@NODEF@@' and pgt != 'bytea':
            # a binary column's MySQL default is an escaped-NUL string, which is not a bytea literal;
            # dropping it is safe because every insert WordPress makes supplies the column (Wordfence tables)
            # carry MySQL's column default: WordPress relies on them (user_url NOT NULL DEFAULT ''), and an
            # insert that omits such a column succeeds on MySQL and fails on PostgreSQL without it (S4 finding)
            du = dflt.upper()
            if du in ('CURRENT_TIMESTAMP', 'NOW()', 'CURRENT_TIMESTAMP()'): d += ' DEFAULT CURRENT_TIMESTAMP'
            elif dflt.lower() == 'null': pass
            elif re.fullmatch(r"-?\d+(\.\d+)?", dflt): d += f' DEFAULT {dflt}'
            else:
                # a zero-date default is invalid in PostgreSQL; rewrite it the way the data is rewritten
                v = dflt.replace('0000-00-00 00:00:00', '0001-01-01 00:00:00').replace('0000-00-00', '0001-01-01')
                d += " DEFAULT '" + v.replace("'", "''") + "'"
        if nullable == 'NO':
            d += ' NOT NULL'
            # MySQL's non-strict mode supplies an implicit default for a NOT NULL column an insert omits,
            # and WordPress and its plugins rely on it; PostgreSQL raises instead, so give the column the
            # same implicit default by type (the Wordfence inserts that failed the S3 gate)
            if 'auto_increment' not in extra.lower() and dflt == '@@NODEF@@' and 'DEFAULT' not in d:
                if pgt in ('bigint', 'integer', 'smallint', 'double precision') or pgt.startswith('numeric'): d += ' DEFAULT 0'
                elif pgt in ('text', 'char') or pgt.startswith('varchar') or pgt.startswith('character'): d += " DEFAULT ''"
                elif pgt == 'timestamp': d += " DEFAULT '0001-01-01 00:00:00'"
                elif pgt == 'date': d += " DEFAULT '0001-01-01'"
                elif pgt == 'time': d += " DEFAULT '00:00:00'"
        defs.append(d)
    if pk: defs.append('PRIMARY KEY (' + ', '.join(f'"{c}"' for c in pk) + ')')
    if pg(f'DROP TABLE IF EXISTS "{t}"', f'CREATE TABLE "{t}" ({", ".join(defs)})') is None:
        failed.append(t); continue
    # Record each column's declared MySQL type where PostgreSQL's own type loses it. MySQL's four TEXT and
    # four BLOB types all become one PostgreSQL type, and with them goes the length MySQL enforces:
    # tinytext holds 255 bytes and longtext four gigabytes. WordPress reads that length out of SHOW FULL
    # COLUMNS and raises its own error before the statement runs, which is how a too-long comment author
    # becomes a WP_Error rather than a database failure. The driver answers SHOW FULL COLUMNS from these
    # comments, so a migrated site keeps the check the same way a freshly installed one does.
    # column_type is MySQL's own spelling of the declaration -- bigint(20) unsigned, varchar(255),
    # decimal(10,2) -- which is the string dbDelta compares against. The declared name goes with it,
    # because PostgreSQL folded it to lower case and WordPress declares ID.
    for name, dt, ct, nullable, prec, scale, extra, dflt in cols:
        mysql_name = origcase.get(name, name)
        comment = f'mysql:{ct.lower()}|name:{mysql_name}'
        pg('COMMENT ON COLUMN "%s"."%s" IS %s' % (t, name, "'" + comment.replace("'", "''") + "'"))
    # unique indexes (beyond the primary key), so that duplicate-key behaviour can be compared later
    uniq = my(f"SELECT index_name, GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics WHERE table_schema='wordpress' AND table_name='{t}' AND non_unique=0 AND index_name<>'PRIMARY' GROUP BY index_name")
    for line in uniq.splitlines():
        iname, icols = line.split('\t'); pg(f'CREATE UNIQUE INDEX "{t}_{iname}" ON "{t}" (' + ', '.join(f'"{c.lower()}"' for c in icols.split(',')) + ')')
    # data
    for f in (f'{DUMP}/{t}.txt', f'{DUMP}/{t}.sql'):
        if os.path.exists(f): os.remove(f)
    subprocess.run([f'{B}/mariadb/bin/mariadb-dump', f'--socket={B}/run/mariadb.sock', '-uroot', f'--tab={DUMP}', 'wordpress', t], capture_output=True)
    path = f'{DUMP}/{t}.txt'
    if not os.path.exists(path): print(f'no dump for {t}'); continue
    data = open(path, 'rb').read()
    n = data.count(b'0000-00-00'); zero_dates += n
    data = data.replace(b'0000-00-00 00:00:00', b'0001-01-01 00:00:00').replace(b'0000-00-00', b'0001-01-01')
    data = data.replace(b'\r', b'\\r')      # MariaDB's OUTFILE escapes \n, \t and \\ but not a carriage return; COPY wants \r
    # PHP serialises protected and private properties with NUL bytes in the name, and PostgreSQL text takes no NUL:
    # the second emulation class. Those rows are skipped and counted (a bytea column would keep them).
    # Escape the NUL reversibly rather than dropping the row, so parity holds. The driver must reverse this
    # on read, or PHP's unserialize will not see the property names it wrote.
    if b'\\0' in data:
        n = data.count(b'\\0'); nul_rows += n
        data = data.replace(b'\\0', NUL_SENTINEL)
        print(f'  {t}: {n} NUL bytes escaped')
    # A bytea column takes bytes, and COPY's text format wants them written as PostgreSQL's hex escape.
    # MariaDB's dump writes the bytes themselves, which COPY refuses, so the whole table fails to load and
    # the site reads an empty table rather than an error. Three of the bed's tables are in this position,
    # all of them Wordfence's, and one of them holds its settings.
    bytea_at = [i for i, c in enumerate(cols) if pgtype(c[1], c[2], c[4], c[5], c[6]) == "bytea"]
    if bytea_at:
        out = []
        for row in dump_rows(data):
            if row == b'':
                out.append(row); continue
            cells = row.split(b'\t')
            for i in bytea_at:
                if i < len(cells) and cells[i] != b'\\N':
                    raw = unescape_tab(cells[i])
                    cells[i] = b'\\\\x' + raw.hex().encode()   # hex holds no tab and no newline
            out.append(b'\t'.join(cells))
        data = b'\n'.join(out)
        print(f'  {t}: {len(bytea_at)} binary column(s) written as hex')
    open(path, 'wb').write(data)
    if pg(f'COPY "{t}" FROM \'{path}\' WITH (FORMAT text, NULL \'\\N\')') is None: print(f'  copy failed: {t}'); continue
    for name, dt, ct, nullable, prec, scale, extra, dflt in cols:
        if 'auto_increment' in extra.lower(): pg(f'SELECT setval(pg_get_serial_sequence(\'"{t}"\', \'{name}\'), COALESCE((SELECT MAX("{name}") FROM "{t}"), 0) + 1, false)')
    loaded += 1
rows_my = sum(int(my(f"SELECT COUNT(*) FROM `{t}`") or 0) for t in tables)
rows_pg = sum(int((pg(f'SELECT COUNT(*) FROM "{t}"') or '0').strip() or 0) for t in tables)
print(f"tables {len(tables)}, loaded {loaded}, rows mariadb {rows_my}, rows postgresql {rows_pg}, zero dates rewritten {zero_dates}, NUL bytes escaped {nul_rows}")
if failed: print("tables that failed to create:", ", ".join(failed[:12]), f"({len(failed)} total)")
