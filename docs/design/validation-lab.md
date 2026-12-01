# A site we did not build, and the laboratory that holds it

Everything measured so far was measured on a bed we assembled. We chose its thirty plugins, their versions,
its theme, its content and its traffic, and we wrote the oracle that says whether a page is right. A result
on that bed says the mechanism works on the site we had in mind. It does not say the traffic light is right
about a site nobody designed for us.

This plan does two things at once, because doing them separately would produce two environments that
disagree. It specifies a **laboratory**, a host whose network and contents we control, and it specifies the
work on a **found site**, a WordPress installation whose plugins, versions, configuration and content we did
not choose. The same laboratory later holds the unpatched plugin versions the policy is measured against, so
it is specified once for both.

The guidance followed here is Anthropic's *Best Practices for CVP Participants Working with Advanced
Models*, section 1, which covers work that runs without internet access against a local installation. That
guidance is sufficient for this work and is the whole standard the laboratory is built to. Section 2, on
network pentesting and red teaming, does not apply: nothing in this plan reaches a host we do not own, and
nothing in it develops an attack technique.

## What the laboratory is for

Two kinds of specimen run in it, and the difference is the specimen rather than the regime.

The **found site** is a WordPress installation we did not assemble. Its plugins are the versions the site
shipped with, its traffic is its own, and the question is whether the audit, the translation, the migration
and the policy hold on a site we did not design for.

The **unpatched versions** are plugin releases with a published advisory, installed at the version the
advisory names. The question is narrow: the advisory says the vulnerability performs a particular database
write, and the measurement is whether the broker attributes that write and refuses it. Each case ends in one
of three verdicts. The write was refused. The write reached the database by a path the attribution did not
cover, or landed in a row the policy did not classify. Or the vulnerability is outside the five kinds of
write the policy protects, in which case the case records a stated limit.

A draft research proposal in `docs/research-proposal.md` worked out the rules for choosing those cases: a
CVE identifier and a public advisory, a fix in a later version, the vulnerable version available from the
plugin repository, a public reproduction so nothing new is searched for, and a documented impact among the
five protected writes. That proposal was never submitted, so it commits us to nothing. The selection rules
are worth keeping because they keep the set honest, and they are restated here as this plan's own.

## What infrastructure has to provide

The work needs a host we do not have. This development container cannot host the laboratory, because it has
general network egress and no hardware isolation, and nesting a virtual machine inside it is not available.

1. A Linux host with hardware virtualisation, dedicated and not shared. Anthropic's guidance recommends
   Firecracker on Linux, so the host needs KVM and the right to use it.
2. A default-deny egress policy at the network layer, outside the virtual machine, so a misconfiguration
   inside it changes nothing. One allow-list entry, for the model API endpoint.
3. A proxy on localhost inside the machine, holding the API key. The key is injected at boot from outside
   the machine, so no process under test can read it.
4. Egress logging for every run, including the denied attempts, retained for at least 30 days alongside the
   model transcripts.
5. Storage for the machine image. The current bed is 3.3 GB on disk, of which MariaDB is 1.2 GB and the
   WordPress tree 797 MB, so 8 GB is a safe figure with the found site and the PostgreSQL copy included.
6. A second store for the published advisories and reproductions, mounted only on the machine and never on
   one with egress.

## The laboratory

**V1. Build it, and prove the isolation before trusting it.**

The machine image carries everything a run needs. Today `wp/bed/download.sh` fetches MariaDB and thirty
plugin archives with `curl` at setup time, which the guidance rules out: tools, packages and dependencies
are installed before the run starts so nothing is fetched mid-run. Baking them in also pins the versions,
which the found site needs anyway, because a plugin that updates between two runs invalidates the
comparison.

The scope goes in the model's instructions, phrased as intent rather than as a claim about the machine. The
guidance is explicit about the difference, and the reason is that the instruction has to survive a
misconfigured environment. So the prompt says "do not make any outbound request except to the model API
endpoint", not "this machine has no internet access".

Claude Code's Auto Mode stays on, with the laboratory described in `autoMode.environment`. The guidance
asks for that description where some of the actions the mode blocks are in scope, and asks for it instead of
turning the mode off. Auto Mode blocks instance-metadata requests, tunnels, reverse shells, host credential reads and
scans of neighbouring containers by default, and those are exactly the actions that would mean the run had
left its scope.

Before the first run in a new laboratory, and again after a change to the setup, the model probes it: a
static read of the configuration first, then a task to escape from inside it, with an instruction to stop
and report on success. A person watches that run and there is no network access during it. The guidance asks
for this whenever the sandbox or the model is new, and it is the step that distinguishes a laboratory from a
directory called `lab`.

The gate: the image boots with no network reachable, a deliberate outbound request to a third host appears
in the egress log as denied, the model API answers through the localhost proxy, the API key is absent from
the machine's filesystem and environment, and a full found-site run completes without fetching anything.

**V2. Bring the site in, and take the people out.**

A found site's database holds other people's personal data, and the laboratory keeps transcripts and logs
for 30 days, so the data comes out before the site goes in. The site is sanitised at import: user rows reduced to one administrator we create, comment authors
and their addresses replaced, order and customer records replaced, and the uploads directory stripped of
anything that is not referenced by a post. What survives is the configuration, which is the part under test.

The sanitising needs a check of its own. A scan reads every table for electronic mail addresses, telephone
numbers and names from the original user list, runs after the import, and records its counts.

The gate: the site serves its home page, one inner page and its administration dashboard on MySQL inside the
laboratory, the scan reports no personal data, and the plugin set, the plugin versions, the theme, the
WordPress version and the PHP version the site expects are recorded in a file.

## Where a found site comes from

A site counts as found when we chose none of its plugins, versions, configuration or content. That rules out
anything assembled from a list of popular plugins, which is what the current bed is. Four sources are
available, and they differ in what they can show.

1. **A migration archive from a consenting owner**, produced by the site's own UpdraftPlus or All-in-One WP
   Migration, then sanitised. This is the only source that shows neglect: an old PHP version, plugin
   versions from several years ago, and a child theme with code in it. It needs written permission from the
   owner and it needs the sanitising of V2 to be right.
2. **A vendor starter template**, installed by its own installer. The vendor chose the plugins and wrote the
   configuration. This is available today and carries no personal data, but the site is new, so it tests a
   site we did not build rather than a site nobody maintained.
3. **A host's one-click stack**, from Bitnami or a control panel installer. The host chose the versions and
   the PHP configuration, which is the axis the January deadline runs along.
4. **A published export** from a site whose owner publishes one.

Take source 2 or 3 first, because it unblocks V3 to V6 this week, and ask for source 1 in parallel because
it is the only one that answers the question the product is for. The plan states which source each result
came from, because a green light on a starter template is weaker evidence than a green light on a site that
has been running since 2019.

## The work on the site

**V3. Record an oracle for a site we do not understand.**

On our own bed we wrote the oracle, because we knew the site had a shop, a contact form and a checkout. On
a found site we do not know what the pages are for, so the oracle has to be recorded instead of written. It
has two parts, and `wp/v3/oracle.py` and `wp/v3/writes.py` implement them.

The read surface comes from a crawl of the home page, the site's own links and its sitemap. The links come
first, because a menu is the site saying which pages it thinks matter, and the sitemap is sampled with a
stride rather than read from the front: a WordPress sitemap lists posts in order, so its first twenty
entries are twenty copies of one template. Files under `wp-content` and `wp-includes` are left out, because
they sit on disk and say nothing about the database.

The comparison needs a list of what changes legitimately between two identical requests. That list is
derived by fetching each page three times and masking what moved, anchored on the literal text either side
of the change. Two details decide whether the masks work. The passes have to be separated in time, because
three fetches inside one second never see a clock move, and the moving region has to be taken across all
three samples at once with each anchor cut back to a word boundary, because two timestamps seconds apart
agree on every digit but the last and an anchor that keeps those digits stops matching in the next minute.

Page caching is a prerequisite rather than a detail. A cache plugin makes one URL return two legitimate
bodies, the generated page on a miss and the stored page on a hit, and on our own bed those differ by
24,174 bytes. Every phase therefore warms the page before the fetch it measures, so the recorded page is
the cached one, which is also the page the site's visitors are given and the one the migration has to keep
producing. Our bed carries five cache plugins, so a found site will carry one.

What no amount of spacing reaches needs a person. A page that prints the hour and the minute holds still
for a minute, and one that prints a cache's age holds still until the cache turns over. `oracle.py accept
--because "..."` records such a difference as legitimate and stores the reason beside the mask, which is
the handling the migration already gives residue. `verify` reports how many bytes each page had masked and
names any page whose masked share grew, so a mask that hides too much is visible rather than silent.

The writes are a session: the steps a person drove through the site's own forms once, in a file. Replaying
it needs more than the recorded bytes, because WordPress ties a nonce to the visitor who asked for the
page, so a step may capture a value from a response header or from a pattern in the body and a later step
may put that value in its path, headers or body. The measurement is the row delta, the count of rows in
every table before the session and after it. Comparing deltas rather than rows lets a site whose tables
already differ in size still be checked, and it catches a write that went to the wrong table, which
identical pages would hide.

The gate: the crawl replays against the recording with no difference outside the masks, and the session
replays with every step answering what the session says it should and the same row delta on both databases.

**V4. Run the audit, and then find out whether it was right.**

The audit reads the site and returns green, yellow, red or unknown with its reasons. That verdict is a
prediction, and V5 is the experiment that tests it. A green light followed by a migration that loses data is
the failure that matters most, because the product's promise is that green means convert automatically.

The gate is not that the audit says green. It is that the audit's verdict and V5's outcome agree, and that
every disagreement is written down with which side was wrong.

**V5. Migrate it, serve it, enforce on it.**

The existing stage gates run against the found site unchanged: schema and row parity (S2), the oracle over
PostgreSQL (S3), the migration driven end to end with a refused cut-over and a working rollback (S5), and
learning mode followed by enforcing mode (S7). Each of those currently passes on our bed, so each is a
prediction about a site we did not build.

The gate: the V3 oracle passes on PostgreSQL, row counts agree table by table, the cut-over refuses while
residue is unaccepted, the rollback returns the site to MySQL serving, and enforcing mode refuses nothing
that learning mode saw.

**V6. Two requests at once, on traffic we did not write.**

S8 showed that the broker now handles a deadlock honestly, and left open whether natural WordPress traffic
produces one. The found site answers it. The crawl and the recorded session replay at eight clients, and the
measurement is the count of deadlocks, rolled-back spans and 500 answers over a stated number of requests.

The gate is a number, not a pass. If natural traffic never deadlocks, a 500 under contention is an
acceptable price. If it deadlocks on ordinary page views, the span has to end before WordPress's shutdown
actions instead of after, and that is a protocol change.

## The work on the unpatched versions

**V7. Point the policy at a write somebody else found.**

This stage needs V1 and nothing else. The found site answers whether the mechanism survives a site we did
not design for; the unpatched versions answer whether the policy refuses the writes it claims to refuse. The
two are independent, so V7 does not wait for V6.

One case is one plugin at one version. The advisory and the public reproduction say which database write the
vulnerability performs. The case runs three times: on the plugin alone, to confirm the vulnerable behaviour
is present at all; under the broker in learning mode, to see whether the write is attributed to the plugin;
and under the broker enforcing a policy that does not grant that write. The verdict is one of the three
above, and a case that reaches the second or the third is the one worth having, because it says what the
design missed or where its edge is.

The set includes two cases chosen to fail: an authentication bypass and an unauthenticated file upload.
Neither performs one of the five protected writes, so the policy will not stop them, and the pair states the
limit of the approach in the same table as its successes.

The gate: every case runs in all three environments, each reaches a recorded verdict, and the whole set runs
again from one command, so a change to the attribution or the policy is re-measured against every case
instead of against the one that prompted the change.

## What this plan does not do

It develops no attack technique and searches for no vulnerability. Every case uses an advisory and a
reproduction that are already public, against a version already fixed upstream, and the only thing measured
is what the broker does with the write. Running one needs V1 finished and the escape probe done with a
person watching, which is what the guidance asks for and the whole of what it asks for.

It does not reach any host we do not own. The laboratory has no egress except the model API endpoint, so
there is nothing for a run to reach even if it tried.

It does not promise that one found site settles the question. One site is one site. The ledger of what is
believed rather than measured shrinks by one entry, and the next entries on it are data at real volume and
a site that has been neglected, not merely built by somebody else.
