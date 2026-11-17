# Writing rules for LLMs

Based on Strunk and White, *The Elements of Style*. The rules are theirs. The notes under each say how a language model breaks the rule, because a model breaks it in its own way. Apply these rules to papers, documentation, commit messages, issue text and on longer replies to the user.

## Composition

**Make the paragraph the unit of composition.** One topic per paragraph. Start a new paragraph when the topic changes, even if the paragraph you leave is three sentences long. Ten sentences on one topic is too many. Split it.

**Begin each paragraph with a sentence that states the topic.** The reader should know what a paragraph is about from its first sentence. Do not begin with background and reach the point at the end.

**Work from a design.** Decide what the document must say before writing it. A model that writes without a plan produces a list of everything it knows. Cut what the reader did not need.

**Define a term before you use it, or do not use it.** Strunk and White assume a reader who shares the writer's vocabulary. A model cannot assume that. Name the thing in plain words the first time: "the step check starts from a state of bounded size; we call that size the bound." After that, use the term.

**Avoid unnecessary technical terms.** Introducing and defining new technical terms can be used to write shorter, clearer, more exact text. However, it must be balanced with readability.

## Sentences

**Use the active voice.** Say who does what. "The step check passes on 51 transitions", not "51 transitions are passed by the step check" and not "the invariant holds on 51 transitions." The passive hides the actor. The nominal form hides the verb.

**Put statements in positive form.** Say what is, not what is not. "The runtime records the result as unknown", not "the runtime does not treat the result as a failure." Use a negative only when the negation itself is the point.

**Use definite, specific, concrete language.** Name the reservation, the cancel command, the booking command. Do not write "a command of the previous cycle." Give the number, the file, the state name. A model drifts to the abstract because the abstract is always safe. The abstract is also useless.

**Spell out a mechanism instead of naming it.** "In-order consumption makes the state unreachable" names an explanation and withholds it. Write the explanation: "A node handles its events in the order they arrived. Once the reservation has handled the next booking command, the earlier cancel command can no longer be in its queue." Twice the words is the right price.

**Omit needless words.** For example "the fact that", "in terms of", "the question as to whether", "there is no doubt but that", "used for X purposes", "in a Y manner". Add the model's own: "it is worth noting that", "importantly", "note that", "in order to", "serves as", "plays a role in", "a variety of", "in the context of". Each of these can be deleted without loss.

**Avoid a succession of loose sentences.** A loose sentence is a main clause with another clause hung on it by "and", "which", "so", or a colon. Three in a row read as a transcript of thinking. Break them into independent sentences, or subordinate one idea to the other.

**Do not stack clauses with colons and semicolons.** A model joins ideas with a colon because the colon postpones the decision about how they relate. Decide. Write two sentences, or write the connective: "because", "so that", "after".

**Express coordinate ideas in similar form.** Items in a list take the same grammatical shape. If one item is a noun phrase, all are. If one is a full sentence, all are.

**Keep related words together.** The subject and its verb stand next to each other. A modifier stands next to the word it modifies. Do not open a sentence with a long adverbial phrase and make the reader wait for the subject.

**Place the emphatic word at the end.** The end of a sentence carries weight. Put the result there, not a qualifier. "The proof passed after six runs" ends on the count. "After six runs, the proof passed, under the default bounds" ends on a hedge.

**One idea per sentence, in a full sentence.** Short does not mean clipped. "Query: the participant is asked" is a label. "Under the query policy, the runtime asks the participant for the operation's status" is a sentence.

## Words

**Write with nouns and verbs.** Adjectives and adverbs are where a model pads. "Robust", "seamless", "comprehensive", "significantly", "effectively", "carefully" add nothing the noun and verb did not say. Delete them and see whether the sentence lost anything.

**Avoid qualifiers.** "Rather", "very", "quite", "somewhat", "fairly", "largely", "arguably" weaken the word they attach to. If the claim is true, state it. If it is uncertain, state the uncertainty as a fact: "measured once", "on one host".

**Avoid fancy words.** "Utilize" is "use". "Leverage" is "use". "Facilitate" is "help" or "let". "Delve" is "look". "Paradigm", "holistic", "orchestrate" (outside its technical sense), "landscape", "journey", "tapestry" are not technical terms and carry no meaning. Prefer the Saxon word to the Latin one, and the common word to the rare.

**Do not construct awkward adverbs.** No "-wise", no "-ly" on a noun. "Performance-wise" is "in performance".

**Prefer the standard to the offbeat.** Standard spelling, standard punctuation, standard word order. A model reaching for variety produces oddities the reader must stop to decode.

## Style

**Place yourself in the background.** Write about the subject, not about the writing. Do not announce what you are about to do, and do not summarise what you just did. "In this section we will discuss" and "As we have seen" are both deletable. The exception is a short paper abstract, where "In this research, we built" is right because the subject of an abstract is the research.

**Do not overstate.** One overstatement makes the reader doubt every plain statement near it. "Proven for every size" needs its conditions in the same sentence or the next. "Never" is wrong when a policy makes it "unless".

**Do not explain too much.** Give the explanation the reader needs to follow the argument. Do not explain why the explanation matters, and do not restate it in different words "to be clear."

**Do not inject opinion.** No "interestingly", "unfortunately", "remarkably". Report the fact. The reader supplies the feeling.

**Do not affect a breezy manner.** No jokes, no exclamation marks, no asides to the reader. Do not moralise and do not praise the reader's question.

**Make sure the reader knows who is speaking.** When reporting what a tool, a paper, or a person said, name the source in the sentence. Do not refer to it by a label you invented during the work.

**Use figures of speech sparingly.** A model produces metaphors in clusters: the mechanism "shines a light", the bug "lurks", the proof "unlocks". One metaphor per document is plenty. Zero is fine.

**Be clear.** When a sentence can be misread, rewrite it. Do not add a clarifying clause to the end of it.

## Patterns that mark text as machine-written

Each of these is a rule above, broken in a recognisable way. Check for them before delivering.

- A sentence opening with "This", "That", "So", "Here" or "It", where the pronoun points back at a whole previous sentence.
- "Not X but Y" and "X rather than Y" used for emphasis where a plain statement of Y would do.
- Three parallel items where the subject had two or four. Rhetorical triplets are a tic.
- A comma appositive restating the noun: "the runtime, a Clojure kernel over PostgreSQL". Make it a sentence or drop it.
- A colon introducing a list inside a sentence, where the items are long enough to be sentences.
- A closing sentence that summarises the paragraph it closes. Delete it.
- "The lesson is", "the point is", "what matters here is", "in other words".
- A hedge and a claim in one sentence: "arguably the most robust approach". Choose one.
- A list rolled into one sentence by semicolons, with roman numerals.
- Em-dashes. Use a comma, a full stop or parentheses, and use parentheses rarely.
- A rhetorical question that the next sentence answers.
- Praise or sympathy directed at the reader.

## Revise

**Revise and rewrite.** The first draft is a record of thinking. Read it once for each rule above that you break most, and fix that rule throughout. Then read it once as the reader, who did not watch you work and knows only what the page says.

Three checks that catch most of the rest:

1. Read each sentence and find its subject and its main verb. If either is hard to find, rewrite the sentence.
2. Read each paragraph's first sentence alone. If the sequence of first sentences does not tell the story, reorder or rewrite.
3. Search for every technical term and find its definition. If the definition comes after the first use, or does not exist, fix that.
