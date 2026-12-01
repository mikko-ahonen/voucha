# Isolated PHP runtimes: a plan to find out whether they can carry the security architecture

*30 November 2026. The broker confines plugins at the database and nowhere else: they share one PHP process,
one address space and one function namespace, and the design states that rather than claiming otherwise
(`wordpress.md` section 8.3 and the open questions). This plan tests whether running plugins in isolated PHP
runtimes can extend the architecture inward, and it is written to be able to fail. The ordering is
deliberate: the three cheapest experiments can kill the idea before anything is built.*

## The question, stated so it can be answered

Not "can PHP be isolated", which is trivial, two processes isolate. The question is whether **WordPress's
synchronous hook semantics survive a runtime boundary at a cost a host would pay, and what that boundary buys
that the database broker does not already give**. Both halves matter. A boundary that preserves semantics but
costs a second a page is useless; a boundary that is cheap but stops nothing the broker already stops is also
useless.

Four facts set the scale. A page view on the 27-plugin bed issues 584 database statements, and hook calls are
more numerous than statements. Hooks are synchronous: a callback receives values and returns modified ones in
the same microsecond. Filters pass objects, and some pass them by reference. Plugins define functions that
other plugins call directly, with no indirection to intercept.

## The experiments, in the order that risks least

### I1. Measure what would have to cross the boundary

Instrument the hook dispatcher and record, for one page view and one checkout, every hook call: its name, the
calling participant, the receiving participant, the count, and for each argument and return value its type.
Nothing is built; this is a census.

*What it decides.* The boundary's traffic, in calls per request and bytes per call if serialised. If a page
view makes tens of thousands of cross-participant hook calls carrying objects, the per-call boundary is dead
and only the coarser designs of I5 remain. This is the cheapest experiment and the most likely to end the
line of work, which is why it is first.

*Gate.* A number, not a pass: cross-participant calls per request, and the share carrying objects.

### I2. Decide what cannot cross at all

From I1's census, classify every argument and return by whether it can cross a runtime boundary. Three
classes cannot: resources (database and file handles), closures, and objects whose identity matters because
the caller mutates them in place and expects the mutation seen. Count each.

*What it decides.* Whether a faithful proxy is even definable. A hook that hands a plugin the `wpdb` object,
or a closure to call later, or a `WP_Query` the callback mutates by reference, has no serialisation that
preserves meaning. If those are common, the boundary must be drawn somewhere other than the hook.

*Gate.* The share of cross-participant hook calls that are proxyable with semantics preserved. Below some
level, I3 is not worth running, and the figure itself is the finding.

### I3. Two runtimes, one page view

The smallest real thing: one plugin moved to a second PHP runtime, its hooks proxied over a local socket, the
rest of the site unchanged. Compare the rendered output byte for byte against the single-runtime baseline,
and measure page time.

*What it decides.* Whether the proxy is correct and what it costs for one plugin. One plugin is the honest
unit: the cost scales with the number of isolated plugins and with their hook traffic.

*Gate.* Identical output on the storefront, the checkout and the admin pages the traffic oracle covers, and
page time overhead reported at the median and the 95th percentile. A correctness failure is a finding about
WordPress's semantics; a cost failure is a finding about the design.

*Run on 30 November 2026, and passed for the smallest cases.* Classic Editor and Duplicate Post each in a
worker of their own: the oracle identical at 39 requests with no failures and one order, the pages identical
apart from LiteSpeed's and Akismet's own timestamps, and page time moving by 0.1 to 0.7 percent. Seven
crossings a request for the first plugin and twenty-two for the second, none failing, with no function the
host could not supply. The page-time figure is not a result: twenty samples put the standard deviation at
19 to 26 milliseconds against a median difference of 2.3, so the bed cannot resolve a cost the worker's own
log measures directly at 5.5 milliseconds a request. Building it found two requirements the arithmetic had missed: the worker must fork
per request or plugin state leaks between requests, and the handshake must carry the WordPress globals the
plugin reads, because Classic Editor compares `$wp_version` before it registers anything. The numbers and
the caveats are in `wordpress-feasibility-results.md`.

### I4. One runtime per plugin, with explicit imports

The capability route. WordPress Playground compiles PHP to wasm and runs it as an instance, which is the only
PHP execution model with a real import boundary: an instance gets exactly the host functions it is given.
Build one instance per plugin with an explicit import list derived from the plugin's observed needs, the same
observation the policy toolchain already does for the database.

*What it decides.* Whether PHP can be given the capability model the language lacks, and at what instantiation
and memory cost per plugin per request. This is the experiment with the highest payoff and the least
certainty.

*Gate.* Instantiation time and resident memory per instance, and whether a plugin runs with imports narrower
than the full PHP surface. A plugin that needs the whole surface gains nothing from the boundary.

*Not ours to build, decided 30 November 2026.* The substrate is real and maintained: Playground publishes
PHP compiled to wasm as an npm package, released the day this was written, and a wasm instance reaches the
world only through the imports its host supplies. That is the capability model PHP lacks. It is still the
wrong project for us to take on. Playground built it to make WordPress instantly accessible without a
server, and says so: its philosophy is a focused framework over alluring add-ons, with every feature judged
against that vision. Confinement is a by-product of targeting the browser, not a guarantee anyone maintains.
Building per-plugin isolation on it would mean owning a security boundary inside somebody else's runtime,
whose standalone build outside Node is still an open question upstream, while the measurements above say the
boundary we could afford buys a sixth of the code at seconds a crossing. The work belongs to whoever owns
the runtime.

### I5. What isolation buys that the broker does not

The experiment that justifies the others, and the one most easily skipped. Catalogue the classes of
cross-plugin interference that are invisible at the database, because they never reach it: one plugin reading
another's in-memory configuration after it is loaded, altering another's values by registering on its
filters, redefining or shadowing a function another plugin calls, and reading credentials another plugin
holds in memory. For each class, state which boundary of I3 or I4 stops it and which it does not.

*What it decides.* Whether memory isolation closes a real gap. The broker already refuses every control write
and confines each plugin's tables and rows, so isolation must be justified by interference that never touches
the database. If the catalogue is thin, the architecture is better served by other work.

*Gate.* A table of interference classes against the boundaries that stop them, with the classes the broker
already covers marked as such. No new attack technique is developed; the classes follow from one address
space, and each is demonstrated by a test plugin reading or altering a second test plugin's own state.

### I6. Partial isolation, which is the likely answer

Full isolation of the render path may be infeasible, and partial isolation may be enough. The render path has
dense, object-carrying hook traffic; the out-of-band paths do not. Scheduled work, REST handlers, admin-ajax
endpoints and webhook receivers each enter with a narrow interface: a request or a scheduled argument in, a
response or a side effect out. Measure what share of each plugin's code runs only in those contexts, using
the same capture the policy toolchain produces.

*What it decides.* Whether a boundary drawn around out-of-band execution covers enough of the code that
matters, at a cost the render path never pays. This is the design most likely to ship, and the measurement is
available from data already captured.

*Gate.* Per plugin, the share of its statements and its code paths that execute only out of band, and the
boundary cost for those paths alone.

## What the experiments found (30 November 2026)

Four of the six ran. The numbers and the method are in `wordpress-feasibility-results.md`; the verdict is
here, because this plan is what it answers.

- **I1.** A page view makes 79,877 hook calls, 22,443 of them across a participant boundary, 597 distinct
  hooks. The per-call boundary is dead on volume alone: at any plausible cost per crossing this is seconds
  a page.
- **I2.** Of those crossings, 98.9 percent carry only scalars, 1.1 percent carry objects, and none carry a
  resource or a closure. So a faithful proxy is definable, which makes the I1 verdict the sharper one: the
  boundary fails on cost, not on meaning.
- **I5.** The interference that memory isolation would stop is real and the broker cannot see it. Two test
  plugins demonstrated all four classes, with zero database statements between them: reading another
  participant's configuration, altering its values on its own filter, shadowing a function it calls, and
  reading a credential it holds. Three of the four need the capability boundary of I4; the one the
  per-hook boundary would have stopped is the one I1 ruled out.
- **I6.** Only 15 percent of statement shapes run exclusively out of band, and the two plugins whose shapes
  are mostly out of band are the two smallest. One fresh process loading WordPress costs a median of 2.9
  seconds, cold.

**I3 and I4 were not run, and will not be.** I7 is why that no longer costs anything. I3 would build the boundary I1 priced out of reach. I4 is the
only design that would stop three of I5's four classes, and the decision against it is not about cost: it
is that the runtime it needs belongs to another project with another purpose, as the note under I4 says.

### I7. The registration, not the address space

Added on 30 November 2026, after the conclusion below was shown to be wrong. The question every experiment
above asked was where to put a wall. The broker never built a wall around the database; it stood at the one
door and checked who was knocking. WordPress has a second door of the same shape: a plugin changes another
plugin's behaviour by registering a callback on a hook that plugin declares. There are 22,443
cross-participant hook calls in a page view and 618 cross-participant registrations in all of the bed's
plugin code, of which 161 hooks need a guard on this site. Registration is 36 times rarer than dispatch and,
unlike dispatch, it is a closed set readable from the code.

*Gate, passed.* The policy generated from the code, 26 grants proposed by a traffic round in learning mode,
one declined by the operator, and then enforcing mode: 39 requests with no failures and one order, 44
refusals all of them the declined registration, the owner's value its own again, at 230 microseconds a
request. The result is in `wordpress-feasibility-results.md`.

The architecture's inward extension is therefore this, and not a process boundary. What follows was written
before I7 and is kept because its measurements still hold.

The architecture's inward extension would otherwise be nothing. The isolation the broker delivers is the database
confinement of the design's section 8, with the means a host can already deploy around PHP beside it: a
pool per site, a file-system root per site, an egress allowlist, and a hardening extension such as
snuffleupagus to deny a participant the functions it has no business calling. None of those is ours to
write. This plan was written to be able to fail, and this is what that looks like.

## The alternatives, compared on what they close and what they cost (30 November 2026)

The four interference classes of I5 are the decision axis, because a mechanism is worth its cost only by
what it stops. Two test plugins demonstrated all four with no database statement between them:

1. reading another participant's configuration out of memory
2. altering its values by registering on a filter it published
3. taking a global function name it calls
4. reading a credential it holds

| mechanism | closes | measured cost | unknown | available |
|---|---|---|---|---|
| in-process mediation at the hook table (I7) | 2 | 161 governed hooks, 230 µs a request | nothing material | built |
| load-time symbol check | 3 | 76 contested names on the bed, zero runtime cost | whether refusal or renaming is right | not built |
| denying introspection, by rewrite or extension | 4 | nothing yet | the dynamic tail | not built |
| on-disk rewrite of plugin source | 3, 4, and 1 where the read is named | nothing yet | 5,360 dynamic constructs it cannot follow | before the cut-over |
| a PHP extension, VM checks and an AST hook | 1, 3, 4, and adds a timeout and a memory bound | nothing yet | all of it | after the cut-over |
| one process per plugin, all plugins | all four | 22,443 crossings a page view, 112 ms at 5 µs | nothing worth knowing | dead |
| quarantine of one plugin in its own process | all four, for that plugin | inbound under 100 crossings a page for 9 of 29 participants; outbound 27 to 41 functions of 53 to 88 | calls per request, and memory if WordPress must be loaded | not built |
| one wasm instance per plugin | all four | nothing; php-wasm is published and maintained | instantiation time and resident memory per instance | after the cut-over |
| the BEAM supervising PHP workers | none by itself, and adds supervision, timeouts and memory bounds | nothing | whether Wasmex plus php-wasm is cheap | after the cut-over |
| replacing `$GLOBALS` with a host-backed object | would close 1 | compile-time fatal since PHP 8.1, and the keyword outnumbers the array 7 to 1 | nothing | impossible |
| hardware memory protection keys | would close 1 and 4 | about 20 cycles to switch a view | nothing | not applicable to an interpreter |
| a patched php-src | 1, and whatever the extension does | one access in seven is through `$GLOBALS` | nothing | behind a measurement |
| a hardening extension such as snuffleupagus | 4, coarsely | none; it ships | nothing | today, and not ours to write |

Four things in that table are worth saying out loud.

**The cheap mechanism we built closes exactly one class**, and the one it closes is the one a boundary
would have closed anyway. It is still worth having, because it costs 230 microseconds and needs nothing
from the stack.

**Quarantine is now a sized problem rather than an argument.** The inbound traffic is bounded by the census
and the outbound surface by I8: about thirty functions for a small plugin, with the pure helpers copied in
and the state accessors reusing the door the broker already owns. What has never been measured is calls per
request, as against call sites in the source, and that is the number I3 should produce.

**`eval` separates the mechanisms more sharply than cost does.** A rewrite cannot see the string; a
boundary and a VM check see it as they see everything. The measurement says the leak is 27 sites in five
vendored libraries plus one formula evaluator, three of which can be configured away, so it is a small leak
that nonetheless only one family of mechanisms has to care about.

**The objection that survived every mechanism has now been tested once, and it held.** I9 brackets every
hook a plugin listens on with a serialise and unserialise, so its callbacks see copies exactly as they
would across a boundary, without any boundary being built. Against Contact Form 7 with 51 hooks bracketed,
the oracle passed identically and the pages were byte for byte apart from a cache plugin's timestamp. One
value could not be copied, `WP_REST_Server`, because it holds closures, and the answer there is a mediated
handle rather than a copy. So the boundary options are not semantically blocked for a small plugin, and the
choice between them is deployability rather than cost or correctness. The same test against WooCommerce's
hooks is the next measurement, since that is where it would fail if it fails.

**The original statement of the objection, kept because it is still the risk:** Of the cross-participant hook calls, 1.1
percent carry objects, and WordPress passes the post, the query and the cart by reference. A filter that
mutates one in place and expects the caller to see it breaks across any boundary that copies, silently.
Cheapness does not help, and neither does ownership of the stack. That is the thing to measure before
building any of the boundary options, and it is what I3's byte-for-byte output comparison was for.

## What each outcome means for the architecture

- **I1 or I2 kills the per-hook boundary.** Then the architecture's inward extension is I6's out-of-band
  isolation, and the render path stays one process with the database confinement as its only boundary. The
  design says so today, and the finding would make that permanent rather than provisional.
- **I3 works and costs little.** Then per-plugin isolation becomes a deployment option for the plugins whose
  hook traffic is light, chosen per site from the census.
- **I4 works.** Then PHP gets an import boundary it does not have, and the policy file gains a second half:
  the host functions a participant may call, beside the tables and rows it may write. That is the strongest
  possible outcome and should be treated as unlikely until measured.
- **I5 comes back thin.** Then isolation is a cost without a benefit, whatever I3 and I4 show, and the work
  stops on its own evidence.

## What this plan does not do

It develops no attack technique and needs no vulnerability material: every experiment uses two test plugins
whose own state is the subject, and the measurements come from instrumenting the hook dispatcher and the
runtimes. It does not touch the CVE-based validation of the broker's assumptions, which stays governed by the
research proposal and its reviewed laboratory. And it assumes the broker of
`wordpress-broker-implementation.md` is in place, because isolation is an extension of that architecture and
not a replacement for it.
