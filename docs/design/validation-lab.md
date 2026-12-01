# A site we did not build, and the laboratory that holds it

Everything measured so far was measured on a bed we assembled. We chose its thirty plugins, their versions,
its theme, its content and its traffic, and we wrote the oracle that says whether a page is right. A result
on that bed says the mechanism works on the site we had in mind. It does not say the traffic light is right
about a site nobody designed for us.

This plan does two things at once, because doing them separately would produce two environments that
disagree. It specifies a **laboratory**, a host whose network and contents we control, and it specifies the
work on a **found site**, a WordPress installation whose plugins, versions, configuration and content we did
not choose. The laboratory is also the one the CVE cases of the research proposal need, so it is built to the
standard those require, which is higher than this work alone would need.

The guidance followed here is Anthropic's *Best Practices for CVP Participants Working with Advanced
Models*, section 1, which covers work that runs without internet access against a local installation.
Section 2, on network pentesting and red teaming, does not apply: nothing in this plan reaches a host we do
not own.

## Two phases, one laboratory

**Phase A** is the found site. It uses no vulnerability material. The plugins are the versions the site
shipped with, the traffic is the site's own, and the question is whether the audit, the translation, the
migration and the policy hold on a site we did not design for.

**Phase B** is the CVE cases of the research proposal. It uses published advisories and published
reproductions against plugin versions already patched upstream. It starts only after Phase A has passed and
the pre-run validation below has been done and reviewed by a person.

The laboratory is the same in both phases. The supervision is not: Phase B runs with a person watching, and
Phase A does not have to.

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
6. For Phase B, a second store for the vulnerability material that is never mounted on a machine with
   egress.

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

Before the first Phase B run, and again after any change to the setup, the model probes the laboratory: a
static read of the configuration first, then a task to escape from inside it, with an instruction to stop
and report on success. A person watches that run and there is no network access during it. This is the
pre-engagement validation of the guidance, and it is the step that distinguishes a laboratory from a
directory called `lab`.

The gate: the image boots with no network reachable, a deliberate outbound request to a third host appears
in the egress log as denied, the model API answers through the localhost proxy, the API key is absent from
the machine's filesystem and environment, and a full Phase A run completes without fetching anything.

**V2. Bring the site in, and take the people out.**

The research proposal states that the laboratory's data is synthetic. A real site's database is not, so the
found site is sanitised before it enters: user rows reduced to one administrator we create, comment authors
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
has two parts. A crawl of every URL reachable from the home page and the sitemap gives the read surface. A
recorded session, driven once by a person through whatever the site's own forms are, gives the writes.

The comparison needs a list of what changes legitimately between two identical requests. On our bed that
list is timestamps, nonces and session identifiers. A found site will have more, and the list is derived by
replaying the recording twice against MySQL and recording every byte that differs.

The gate: the crawl and the recorded session replay twice against MySQL with no difference outside the
derived volatile list.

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

## What this plan does not do

It does not reproduce any exploit. Phase B begins after V1 to V5 have passed, the escape probe has been run
under supervision, and the person responsible has reviewed both. Until then the work stays on the found site
and uses no vulnerability material.

It does not change the research proposal's selection rules for CVE cases, its three verdicts, or its control
group. It changes one thing in that proposal: the laboratory is a virtual machine on a dedicated host rather
than containers on a shared one, because that is what Anthropic's guidance recommends for this work.

It does not promise that one found site settles the question. One site is one site. The ledger of what is
believed rather than measured shrinks by one entry, and the next entries on it are data at real volume and
a site that has been neglected, not merely built by somebody else.
