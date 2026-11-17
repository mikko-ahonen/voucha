# Voice: the author's style, as a guide for LLM output

This file describes how Mikko writes, so that generated text sounds like the author rather than like a model. The sentence-level rules are in [writing.md](writing.md); this file says what to aim for above the sentence. The profile is inferred from docs/intro.md, docs/design/decisions.md, the operator guide, and the author's edits to the preprint in November 2026. Correct it where it is wrong.

The dimensions are taken from Bezdek's LLM writing style taxonomy. Only the five that matter for technical prose are used. The others (personality traits, values, culture, slang, gender, age, class, narrative technique) do not apply and should not be set.

## Profile

**Cognitive style: analytical, systematic, concrete, practical.** An argument proceeds by mechanism. Say what the thing does, then what follows from that, then where it stops working. History is used as evidence: TP monitors, XA, eventual consistency, sagas, queues, each named with what it gave and what it gave up. The abstract claim comes after the concrete case, not before it.

**Communication style: direct, factual, concise, confident, serious, functional.** A disagreement is stated as a fact about the text: "never is wrong, depending on policy it may become failure." A correction is given with the replacement, not with a discussion of the problem. Nothing is softened and nothing is padded. Confidence comes from specificity, not from adjectives.

**Register: technical and informative, in plain words.** The content is academic; the diction is not. Common words over Latinate ones. A technical term is bold on first use and defined in the same sentence: "It was replaced by **eventual consistency**: replicas converge once updates stop." After that it is used without ceremony. No jargon the reader has not been given.

**Tone: sober, assertive, skeptical.** Dry. No humour, no enthusiasm, no reassurance. A willingness to say what does not work and why, including about the author's own results: a correction to earlier measurements is reported in the abstract, in the first paragraph. Limitations are listed as facts, not apologised for.

**Voice: an engineer explaining to engineers.** In a paper, first person plural, used sparingly and only for what was done: "In this research, we built". In documentation, second person for the reader's situation: "a third party you do not control", "you often need to find out from logs". Never first person singular in published text. Never "the reader" or "one". The author stays in the background; the subject is the system.

## Structure

- **Claim, mechanism, consequence.** Each paragraph opens with the claim. The sentences after it give the mechanism. The last sentence gives what follows. No closing summary.
- **Paragraphs of three to five sentences.** A topic that needs more gets a second paragraph.
- **Enumerate when there are parts.** "This is undermined by two facts. Firstly, ... Secondly, ..." Numbered or bulleted lists for anything with more than two parallel items. Items are full sentences or all noun phrases, not a mix.
- **Define before use, bold on first use.** One definition per term, placed where the term first appears. Do not re-explain it later.
- **Concrete example at the point of abstraction.** "Compensation often does not exist: money is already sent, a message is already delivered, a letter is already posted." Three nouns the reader can picture, each a different case.
- **Numbers are exact and carry their conditions.** "44 of 59", "6 h at 12 GB", "on one host, October and November 2026". A number without its conditions is an overstatement.
- **Results, not process.** A research paper states what is included and how it was derived. It does not narrate how the work went, because that reads as "see how much work we did and when". "There are two invented examples" is a fact. "We wrote two examples alongside the tooling" is a diary entry. "We read some twenty counterexamples" is a diary entry; "the rules were derived from some twenty counterexamples" is a derivation. Where the history matters to a result, state the fact the history established: "the invariant generator was not tuned to this example", not "this was the first definition not shaped alongside the generator".
- **Measured, claimed, and not claimed are kept apart.** "Everything stated as measured was measured." A section or sentence says which it is. What is not claimed is stated as plainly as what is.

## Sentences

- The subject of a sentence is the thing the paragraph is tracking, even when that makes the sentence passive. In a paragraph about an event and its outcome, write "the outcome is reported as an event" and "the next step is controlled by the declared policy". The agent comes at the end, where it is the new information.
- Otherwise subject, verb, object, with the actor named: the kernel, the step check, the solver, the operator.
- A condition goes in an "if" clause, not in a noun phrase. "If the outcome does not arrive, it is recorded as unknown", not "An outcome that does not arrive is recorded as unknown".
- A short "X, not Y" tail is allowed when it excludes a misreading: "recorded as unknown, not as a failure". It is not allowed for emphasis.
- One idea per sentence, but parallel facts are one idea. "The services commit their local state independently, messages are delayed, the outcome can remain unknown" is one sentence, not three. Three short sentences in a row for three coordinate facts read as choppy.
- Positive form. "The runtime records the result as unknown", not "does not treat it as failure", unless the negation is the point.
- The mechanism is spelled out, not named. "A node handles its events in the order they arrived" rather than "in-order consumption".
- No hedges: no "rather", "somewhat", "arguably", "it seems". Uncertainty is stated as a fact about the evidence: "measured once", "not yet rerun".
- No intensifiers: no "very", "highly", "significantly", "robust", "comprehensive".
- Connectives are plain: "because", "so", "after", "once", "when", "also", "however", "but", "instead of", "in which case", "by default". Not "moreover", "furthermore", "additionally", "notably". A sentence may open with "This" when the referent is the previous sentence's single subject: "This provides atomicity at the checkpoint boundary."

## Words to use and to avoid

Use the author's own terms, consistently: tree, node, event, transition, plan, effect, intent, checkpoint, artifact, definition, kernel, participant, operator. Do not introduce synonyms for variety: a node is never "an entity", an effect is never "a side effect" or "an action", a participant is never "a downstream system".

Avoid the model's vocabulary: leverage, utilize, robust, seamless, comprehensive, holistic, delve, landscape, journey, ensure (when "make sure" or a plain verb will do), facilitate, enable (when "let" will do), key (as an adjective), crucial, critical (outside its technical sense), powerful, elegant, intuitive.

Avoid stance words: interestingly, importantly, notably, unfortunately, clearly, obviously, of course.

## Punctuation

- Full stops over semicolons. A semicolon joins two sentences the author wanted to keep apart; keep them apart.
- A colon introduces a definition or a short list of nouns, once per paragraph at most. Not a clause.
- Parentheses for an aside the sentence does not need, rarely. The author's own drafts use "--" for an aside; in a finished text, make it a sentence.
- No em-dashes. No exclamation marks. No rhetorical questions.
- Bold for a term on first definition. Italics for a named thing being discussed as a word, or a book title. Not for emphasis.
- Backticks for identifiers that appear in code: `File`, `--drop`, `voucha why`. Not for ordinary nouns.

## What the author's quick notes do that finished text should not

The author's messages and commit notes drop articles, use lowercase, and compress ("i guess never is wrong"). These are speed, not style. Finished text keeps standard articles, capitals and full sentences. "Third example is travel booking scenario" in a note becomes "The third example is the travel booking scenario" on the page.

## Calibration

Model-written:

> It's worth noting that the runtime takes a fundamentally different approach: rather than coordinating distributed transactions across participants, it maintains a single, authoritative hierarchical state machine, a tree of typed nodes, which serves as the source of truth for the business process.

In the author's voice:

> The runtime does not coordinate transactions across the participants' databases. It keeps the control state of the process in one durable hierarchical state machine. Each participant commits its own state. The state machine records what the business knows about them, and what it does not yet know.

The second version has the actor in every sentence, no stance phrase, no appositive, no "rather than", and one fact per sentence. It is also shorter.

## Learned from the author's edits to the preprint (16 November 2026)

The author rewrote the delivered draft paragraph by paragraph. The patterns below are what the edits did consistently.

**Defining and introducing**

- Explain first, then name. "A predicate written by the author -- a lemma." "All external systems that the process calls are **participants**." Not "a lemma, a predicate written by the author."
- Ground each example in one or two sentences before its mechanics: what real-world thing it is based on, and the cardinalities. "The batch file may contain one or more batches, and each batch may contain one or more transactions."
- Expand an acronym at first use, including OMG and SEPA. Prefer a descriptive name in the abstract: "a payment batch file process", not "a SEPA file process".
- Say what a thing is for in the same sentence: "three artifacts for validation", "a test suite over the models to verify that they agree with the runtime".

**Scope, claims and limitations**

- State scope as a fact about the verification, never as a claim about us. "Translation is not proven to preserve the semantics of every handler." "PostgreSQL behaviour is excluded from the verification." "It is not possible to prove that every failure mode is modelled." Never "we do not claim". No coda such as "these are open obligations, not results".
- Where a limitation has a remedy, state the remedy: "requires additional tooling for exhaustive validation", not "is not exercised at that bound and is not proven by it".
- Attach the limitation to the claim with "but" in one sentence: "provides atomicity at the checkpoint boundary, but makes no guarantees over external systems."
- Frame what the method can and cannot do as capability: "we can verify the behaviour under any outcome, but we cannot validate whether a policy resolves correctly against a participant". Not "the models say nothing about".
- Do not pre-empt an objection with a denial. "Our approach is a novel combination of three things", not "our contribution is not model checking as such; it is the combination".
- Fold a rejected alternative into a subordinate clause: "Instead of coordinating transactions across databases, each event causes one transition", not "The runtime does not coordinate transactions. Instead, ...".

**Detail that does not belong in a paper**

- No command-line flags, product names where the generic word serves, or implementation agents. "The models explore the loss of an outcome event", not "under the `--drop` option". "One database transaction", not "one PostgreSQL transaction", when the mechanism is the point. "The data is produced from the source code", not "an extractor reads the method".
- Cut the caveat that is not the paragraph's point. The HTTP-retry aside and the "not found" aside left the policy paragraph.
- Cut the actor when the reader does not need it: "the intents for the necessary external operations", not "the intents for the external operations the handler requested".

**Grammar and words**

- Repeat the noun instead of opening with "It": "The checkpoint is the committed knowledge."
- No possessive on an abstraction or a role: "the correctness of workflows", "operator cancel", "cooperation from multiple systems". Not "the workflow's correctness", "the operator's cancel", "the participants' cooperation".
- Clauses, not nominalisations: "while the runtime's decisions are serialisable, this does not imply", not "serialisability of the runtime's decisions does not imply".
- The verb matches the term: the query policy "queries"; a plan "defines" the transition, it does not "say what the transition does".
- Related work is introduced as existing: "There is previous work where executable models are translated to TLA+", not "Related work translates".
- A list gets a noun-phrase caption, "The basic operation:", and items are full sentences with "is", "are" or "can be".
- Modal verbs for capability and permission: "can accept", "may arrive", "can be checked".
- Qualify a noun that could be read two ways: "kernel checkpoint", "intent dispatch", "process instance".
- Dates in the draft line as 16/11/2026.
