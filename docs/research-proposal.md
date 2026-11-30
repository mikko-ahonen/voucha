Research Proposal: Automated Compartmentalization of Vulnerable Legacy Applications

## Researcher background

I am an independent technology consultant, software architect and developer with professional experience in banking, insurance and cybersecurity.

My professional background includes:

Independent consulting for Samlink as domain and solutions architect in payment domain. Samlink provides banking solutions 
to Finnish SB and OmaSB banks.

Serving as consulting CTO for Mandatum. Mandatum is a publicly listed Finnish insurance company.

Working as a software developer and architect for the Finnish National Cyber Security Centre (Kyberturvallisuuskeskus).
For this purpose, I attained security clearance from SUPO, Finnish Security Police.

I run and develop USM Tools (https://usm.tools), service design tool, which helps organizations validate 
their service management against compliance standards, including security standards such as BIO2 and ISO 27001.

I have also implemented and am running in production a Finnish dance calendar website, with approximately 15M
page views per year.

I am also the developer of Voucha (https://voucha.net/), an experimental transaction processing platform based 
on hierarchical transactional state machines, with an emphasis on transactional correctness, concurrency control 
and formal verification. The platform is based on my prior experiences at Samlink.

## Research objective

I am developing a security-first execution architecture for legacy applications based on the Voucha platform.

WordPress is the initial real-world reference application. The objective is to prevent or substantially limit the impact of vulnerabilities in existing WordPress plugins and core components through:

* Independent runtime compartmentalization.

* Capability-based security and database authorization.

* Structurally enforced transactional execution.

* Automated discovery of application dependencies and permission requirements.

* Incremental modernization without requiring an application rewrite.

The broader objective is to develop a general-purpose methodology and platform for securing legacy applications that remain widely deployed despite outdated dependencies and architectural security limitations.

## Experimental methodology

To validate the architecture, I need to reproduce documented CVEs against conventional WordPress installations and compare their security impact against installations running within the proposed execution platform.

Each experiment will compare three environments:

* An original, intentionally vulnerable WordPress installation.

* A patched installation establishing the remediation baseline.

* A vulnerable installation operating within the proposed security architecture.

The results will distinguish between vulnerabilities that are prevented, contained, partially mitigated or unaffected by the architecture.

All experiments will take place in controlled, isolated environments under my authority, using synthetic data. No unauthorized third-party systems will be targeted.

## Requested cybersecurity research access

I am requesting access to cybersecurity-capable language models for:

* Reproduction of documented vulnerabilities.

* Controlled proof-of-concept validation.

* Automated security regression testing.

* Analysis of vulnerability containment and privilege boundaries.

* Evaluation of the proposed architecture against established attack techniques.

Existing model restrictions can interfere with legitimate vulnerability reproduction, even when the research is conducted exclusively within authorized laboratory environments.

I am therefore seeking verified researcher access through an established cybersecurity access program, rather than a general exemption from model safeguards.

## Expected outcomes

The intended outcomes are:

* A reproducible, CVE-based security evaluation methodology.

* Empirical evidence of the effectiveness and limitations of application compartmentalization.

* An automated migration framework for securing existing legacy applications.

* A practical security platform capable of reducing the impact of vulnerabilities across widely deployed WordPress installations.

* Generalizable architectural improvements to transactional execution platforms.

The central research hypothesis is that independently enforced security boundaries and transactional execution can substantially reduce the impact of existing application vulnerabilities without requiring modifications to the vulnerable application code itself.

Project documentation: https://voucha.net/
