# Research proposal: enforcing a security policy under an unmodified legacy application

## Researcher background

I am an independent IT professional, working typically in technical lead roles. 

Previously, I worked as senior developer/architect for the Finnish National Cyber Security Centre (Kyberturvallisuuskeskus), and for that work I hold a security clearance from the Finnish Security and Intelligence Service (Suojelupoliisi, SUPO).

My other professional work is in banking and insurance. I consulted for Samlink as domain and solutions architect in the payment domain; Samlink provides the banking systems of the Finnish Savings Banks and Oma Savings Bank. Earlier, I served as consulting CTO for Mandatum, a listed Finnish insurance company.

Due to the nature of my work, most of my background information is not in my LinkedIn profile.

I develop and run USM Tools (https://usm.tools), a service design tool that validates an organisation's service management against compliance standards, among them ISO 27001 and BIO2. I also run a Finnish dance calendar (https://tanssi.io) in production, at about 15 million page views a year.

I am the author of Voucha (https://voucha.net), an open-source transaction processing platform, described below. 
Voucha is based on my work in gradually migrating a legacy payment system from a mainframe to a hybrid platform.
The proposed work extends the Voucha platform to secure an existing application without touching the code. 

## Voucha - The platform the research rests on

Voucha executes a business process as a durable hierarchical state machine. It allows transactional guarantees that are typically coded by hand in modern systems. It is a descendant of Transaction Processing monitors (TP Monitors) such as CICS and Tuxedo typically used to build robust systems on the mainframe.

Voucha allows multiple systems to co-operate on complex business processes, but does not rely on distributed transactions or compensation algorithms such as sagas. Voucha keeps track of the known global state of the processes, and records any modifications as intents. When the state of the intent is unknown, the state is resolved according to predefined policies, such as retries and status queries.

The Voucha platform includes a formal verification system. The compiler generates a P model, a TLA+ specification for exhaustive checking, and a typed TLA+ specification for inductive invariant checks, all derived from the state machine definitions.

This approach avoids many of the distributed error scenarios that are typical in complex enterprise environments, where many systems, some outside the organization boundaries, need to co-operate in a business process.

## Research objective

The research hypothesis is that a security layer preventing participants (existing applications, for example WordPress plugins or templates) from unauthorized modifications can mitigate many types of vulnerabilities in legacy systems.

The preliminary research indicates that resource modifications can be validated against a declared security policy without modifying existing code of the participants. This opens up a clear migration path for replatforming existing, insecure code.

WordPress is a good target for this research, as the WordPress security situation is critical. In November 2026, 53 percent of the installations that report to wordpress.org ran a PHP version that loses support on 1 January 2027. As WordPress does not update a plugin whose new version requires a newer PHP, these installations will most likely keep their last plugin versions and stop receiving security fixes.

Voucha provides a solid base for building such a security layer. This research will extend Voucha with a WordPress Broker, which enforces the security policies under an unmodified WordPress installation. The Broker is built as a database drop-in, using prior database interoperability projects. It attributes every statement to the plugins and themes on the call stack, checks the statement against a policy, holds the writes of one request in one transaction, and records outbound calls as intents. The Voucha runtime executes the intents. The application code can be run unmodified, and the plugins can keep running on PHP.

The research prototype contains the statement attributions for the participants, the transaction protocol, the policy check, and the statement capture. It is based on a test installation of WordPress 7.0 with seven plugins. The target database is Postgres, and the current ongoing work is to translate MySQL statements to PostgreSQL, and provide a mechanism for per-site migration. Future research targets the isolation of plugins from each other, and runs each in its own PHP process.

## The security model

A **participant** is a plugin, a theme or the application core. A **policy** is a file that states, for each participant, the tables, the rows and, later, files it may write. A **control write** is a write that changes who may act on the installation or what code the installation runs. For example: user created or its identity changed, a role or capability changed, a plugin or theme activated, the address of the installation is changed, and the role granted for new users in the open registration.

A statement that performs a control write runs only if every participant on its call stack holds the grant for the write. The policy is enforced, and attribution covers the whole call stack -- WordPress request handling typically contains nested calls. Each participant will have their own security role at the database level, and all database credentials are accessible only via Broker. Any connection against the policy is refused at the Broker.

We have run a model checker over every sequence of statements allowed by the architecture. It holds over the possible 1,194 distinct states while the policy is enforced, attribution covers the whole call stack, and the database is reached only through the Broker. Each is necessary: drop one, and a participant can perform a control write.

The system currently does not validate scheduled code. The schedules are stored as option rows, so any plugin that schedules an event must be able to write on the option rows. Therefore, a row-level mechanism cannot separate a plugin modifying its own schedule from a plugin that accesses the schedule of another plugin. Future work will address this gap.

This approach cannot prevent all kinds of compromises. Administrator sessions may legitimately access any data, and the approach is limited to confining participants (plugins, templates etc.), not principals such as particular users. Similarly, direct database and filesystem access cannot be enforced without a protected PHP runtime. The approach also does not address unauthorized read access, because the policy only addresses modifications.

## Experimental methodology

Firstly, the mechanism has been established by model checking and by enforcement. The transaction protocol was modelled based on analysing the application, specifically the nested calls inside it. In our experiments, we tested that the policy refuses offending control writes from a plugin, while ordinary traffic passes enforcing mode with no statement refused.

The assumptions of the mechanism were deduced empirically. The approach assumes that every statement reaches the database through the object the drop-in replaces, that attribution survives the path a real vulnerability takes, and that the write a vulnerability performs lands in the row the policy classifies as control. Those are claims about real code, and a published vulnerability is the real test.

Each case is run a vulnerable clean installation without the layer, the patched installation as the remediation baseline, and the vulnerable installation under the layer. Based on these results, we classify each case:

1. The offending control write was refused.
2. The offending control write reached the database by a path the attribution did not cover, or it landed in a row the policy did not classify. This is to verify the design of our approach.
3. The vulnerability does not belong to the protected set. We verify that each such violation belongs to one of the three exclusions above.

We select cases based on the following criteria:
1. The case has a CVE identifier and a public advisory
2. It is fixed in a later version of the plugin
3. The vulnerable version is available from the plugin repository
4. A reproduction is already public, so we are not searching for new vulnerabilities
5. The documented impact is one of the five types of writes we protect against.

As a control group, we also include two cases, an authentication bypass and an unauthenticated file upload, to demonstrate the stated limits of the approach.

## Requested access

I am requesting access to a model permitted to work with published vulnerability material in a laboratory, through an established cybersecurity research programme rather than as an exemption from safeguards. 

The tasks the model is used for:

* Setting up the environment: installing the vulnerable plugin version and confirming, from its public advisory and public reproduction, that the vulnerable behaviour is present before the layer is applied.
* Reading the advisory and the vendor's patch to determine which database write the vulnerability performs and which policy grant governs it.
* Observing, under the layer, whether that write is attributed and refused, and recording which of the three verdicts the case reaches.
* Automating the three-environment comparison as a regression suite, so that a change to the policy or the attribution is re-evaluated against every case.

General-purpose model safeguards appear to refuse these tasks even inside an authorised laboratory, because the material is vulnerability-related, which is why verified researcher access is needed. The work reproduces only already-published vulnerabilities in already-patched versions. It develops no new exploit and searches for no new vulnerability. All work is in an isolated laboratory under my control, with synthetic data, and no third-party system is accessed.

## Environment, outputs and limits

The laboratory is a single isolated host, and tests are run inside containers without outbound network access. Data is synthetic. The vulnerable plugin versions and their public reproductions are the only attack material, and they stay in the laboratory. Any proof-of-concept code is already public.

The outputs of the research are:
1. a selection-ruled set of CVE cases with applicability
2. the enforcement results for the cases
3. the attribution and policy findings
4. pre-recorded limits

The negative and the outside-the-set results are reported in full and the project will be published as open source, and the results will be targeted for research papers.

Project source, the design and result documents referenced above are in the project repository. The research target is summarised at https://voucha.net/research.html, and the platform itself at https://voucha.net.
