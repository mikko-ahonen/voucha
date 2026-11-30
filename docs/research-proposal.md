# Research proposal: enforcing a security policy under an unmodified legacy application

## Researcher background

I am an independent software architect and developer. I have worked as a developer and architect for the Finnish National Cyber Security Centre (Kyberturvallisuuskeskus), and for that work I hold a security clearance from the Finnish Security and Intelligence Service (Suojelupoliisi, SUPO).

My other professional work is in banking and insurance. I consulted for Samlink as domain and solutions architect in the payment domain; Samlink provides the banking systems of the Finnish Savings Banks and Oma Savings Bank. I served as consulting CTO for Mandatum, a listed Finnish insurance company.

I develop and run USM Tools (https://usm.tools), a service design tool that validates an organisation's service management against compliance standards, among them ISO 27001 and BIO2. I also run a Finnish dance calendar in production, at about 15 million page views a year.

I am the author of voucha (https://voucha.net), an open-source transaction processing platform, described below. The work proposed here extends that platform to secure an existing application whose code is not changed.

## The platform the work rests on

Voucha executes a business process as one durable hierarchical state machine, and it gives that process the transactional guarantees an ordinary application has to assemble by hand. One input event is processed in one database transaction, which ends in one checkpoint. The intents for the external operations the step requires are recorded in that same transaction. The operations run after the commit, independently of it, and each outcome is reported as an event. If an outcome does not arrive, it is recorded as unknown, not as a failure, and the next step is decided by the policy the definition declares: a retry under the same idempotency key, a status query, an operator's decision, or a timeout event the definition handles. The process state is explicit in the database, so an operator inspects a state rather than inferring one from logs and dead-letter queues.

The platform's formal part is what makes it a basis for a checked security claim rather than an assertion. From one intermediate representation of the handlers the compiler generates a P model, a TLA+ specification for exhaustive checking, and a typed TLA+ specification on which Apalache checks an inductive invariant derived entirely from the definition, with no lemma written by hand. On two of the three examples the framework's properties and the examples' declared business properties are proven for every size, under a stated abstraction and relative to a bounded starting shape. On the third, a travel booking transcribed from the Object Management Group's *BPMN 2.0 by Example*, they are proven on 51 of 59 transitions, and the eight that remain name one guarantee the generator does not yet derive. Measurements were taken on one host with 8 cores and 30 GB of memory, in October and November 2026.

Two things follow for the application secured here. The transaction that the application's writes join is one whose correctness is checked rather than assumed. And the external calls that an application makes inline, with no record and no policy, become intents recorded in the same transaction as the data they belong to, which is the difference between a payment with an unknown outcome and a second charge.

## Research objective

I am building a layer that enforces a security policy under an unmodified WordPress installation, and a path by which such an installation is replatformed without being rewritten. WordPress is the first application because the population that needs it is identifiable and large: on 28 November 2026, 53 percent of the installations that report to wordpress.org ran a PHP version that loses support on 1 January 2027, and WordPress does not update a plugin whose new version requires a newer PHP, so those installations keep their last plugin versions and stop receiving those plugins' security fixes.

The layer is a database drop-in. It attributes every statement to the plugins and themes on the call stack, checks the statement against a policy, holds the writes of one request in one transaction, and records a plugin's outbound calls as intents that the voucha runtime executes after the commit. The application's code is not modified, and the plugins keep running on PHP.

What is built and measured is the attribution, the transaction protocol, the policy check and the statement capture, on a test installation of WordPress 7.0 with seven plugins. What is designed and not yet built is the translation of the site's MySQL statements to PostgreSQL and the per-site migration that uses it. What is not addressed is the isolation of plugins from each other inside the PHP process; they share one address space, and the design states this rather than claiming otherwise.

## The security property

Three terms. A **participant** is a plugin, a theme or the application core. A **policy** is a file that states, for each participant, the tables and the rows it may write. A **control write** is a write that changes who may act on the installation or what code it runs, and there are five: a user created or its identity changed, a role or capability changed, a plugin or theme activated, the installation's addresses changed, and open registration or the role new users receive.

The property is this. In enforcing mode, a statement that performs a control write runs only if every participant on its call stack holds the grant for that write. It rests on three parts: the policy is enforced rather than logged; attribution covers the whole call stack rather than the frame nearest the statement; and the installation's database credentials are usable only through the broker, so a connection the drop-in did not make is refused at the database. The third part is a requirement on the host, not an assumption about plugins, and the project does not implement it.

The property was checked with a model checker over every sequence of statements the architecture admits, with the three parts as switches: it holds with all three in force over 1,194 distinct states, and fails when any one of them is removed. The witness in each case is a mechanism rather than an attack. Without enforcement, a participant that holds no grant writes control. With attribution by the nearest frame, a participant that the policy names for a control write becomes a deputy for every participant that can call its functions. Without the backstop, a connection the drop-in did not make writes control unattributed.

A sixth write is not protected, and the reason is stated rather than omitted. Scheduled code is one option row holding every schedule on the installation, and any plugin that schedules an event rewrites that row; three of the test installation's plugins do so in ordinary use. A row-level mechanism cannot separate a plugin adding its own schedule from a plugin planting another's.

Three classes of compromise are outside the property, and naming them is part of the claim. A session that is already an administrator's, because the mechanism confines participants and not principals. Code execution as the installation's own user, whose database part the backstop closes and whose filesystem part it does not. And reads, because the policy confines writes and deletes only.

## Experimental methodology

The work has two kinds of validation, and they answer different questions.

The property over the mechanism is established by model checking and by enforcement, and this part is complete for what is built. The transaction protocol was modelled with the application's own nesting and participants that may issue any statement: three properties fail against the application as it stands and hold under the protocol's rules, over 38,391 distinct states. The policy was modelled as above. Both were then run as code on the test installation: the protocol's rules hold a checkout whole against a plugin that issues a raw commit, a raw transaction start, a schema change or an exception inside it, and the policy refuses the three protectable control writes that a test plugin attempts, including one issued through the core's own user API with the plugin on the stack. Ordinary traffic passes enforcing mode with no statement refused.

The assumptions behind the property are empirical, and that is what the requested access is for. The model assumes that every statement reaches the database through the one object the drop-in replaces, that attribution survives the path a real vulnerability takes, and that the write a vulnerability performs lands in the row the policy classifies as control. Those are claims about real code, and a published vulnerability is the honest way to test them. Each case is run in three environments: the vulnerable installation as published, the patched installation as the remediation baseline, and the vulnerable installation under the layer.

Each case ends in one of three verdicts, and the second is the one the experiment is for.

1. The assumptions held, and the control write was refused.
2. The write reached the database by a path the attribution did not cover, or landed in a row the policy did not classify. This is a finding against the design.
3. The vulnerability's goal lies outside the protected set. This is predicted in advance from the three exclusions above, and recorded as a limit rather than reported as a result.

Cases are selected by a rule fixed before the work starts. A case has a CVE identifier and a public advisory; it is fixed in a later version of the plugin, and the vulnerable version is available from the plugin repository; a reproduction is already public, so none is developed here; and its documented impact is one of the five protected writes. Two further cases are included whose impact is outside the set, an authentication bypass and an unauthenticated file upload, to demonstrate the stated limits rather than omit them.

## Requested access

I am requesting access to a model permitted to work with published vulnerability material in a laboratory, through an established cybersecurity research programme rather than as an exemption from safeguards. The tasks that need it are:

* Standing up the laboratory: installing the vulnerable plugin version and confirming, from its public advisory and public reproduction, that the vulnerable behaviour is present before the layer is applied.
* Reading the advisory and the vendor's patch to determine which database write the vulnerability performs and which policy grant governs it.
* Observing, under the layer, whether that write is attributed and refused, and recording which of the three verdicts the case reaches.
* Automating the three-environment comparison as a regression suite, so that a change to the policy or the attribution is re-evaluated against every case.

General-purpose model safeguards can refuse these tasks even inside an authorised laboratory, because the material is vulnerability-related, which is why verified researcher access is the appropriate route. The work reproduces only already-published vulnerabilities in already-patched versions. It develops no new exploit and searches for no new vulnerability. All work is in an isolated laboratory under my control, with no network egress and synthetic data, and no third-party system is touched.

## Environment, outputs and limits

The laboratory is a single isolated host with no outbound network access. Data is synthetic. The vulnerable plugin versions and their public reproductions are the only attack material, and they stay in the laboratory. Any proof-of-concept code is already public; none is published anew.

The outputs are: a selection-ruled set of CVE cases with a three-verdict result each; the model-checked property and the enforcement results that stand behind the first verdict; the attribution and policy findings behind the second; and the pre-recorded limits behind the third. The negative and the outside-the-set results are reported in full, because a security claim that reports only its successes is not one.

The hypothesis is falsifiable and is stated so it can fail: in enforcing mode, no participant that the policy does not grant a control write can perform one, by any path through the application's code, without modifying that code. A single case of the second verdict falsifies it for the design as it stands, and such a case is a result of the work, not a failure of it.

Project source and the design and results documents referenced above are in the project repository. The research target described here is summarised at https://voucha.net/research.html, and the platform it rests on at https://voucha.net.
