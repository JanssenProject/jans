# AGENTS.md - Janssen Documentation

These rules apply to all files under `docs/` and to any prose, guides, or `README.md` files written elsewhere in the repository.

## Writing Style Rules

- Consult [CONTRIBUTING.md](CONTRIBUTING.md) before writing or editing documentation.
- Use direct writing style.
    - Use 
      ```
      The FIDO2 server exposes read-only endpoints that make the trust state visible. They are diagnostics
      only.
      ```
      instead of
      ```
      Trust misconfiguration is one of the harder FIDO2 problems to diagnose, because it reaches the end user
      as a generic registration failure. An authenticator that was working yesterday starts being rejected,
      and nothing in the response says why.

      The FIDO2 server exposes read-only endpoints that make the trust state visible. They are diagnostics
      only — they never change attestation behavior.
      ```

## Vale Rule Checks

Test all documentation changes locally with [Vale](https://vale.sh). Install Vale, then run `vale sync` from the repository root to install the configured styles. Run `vale path/to/file.md` for each changed file. New content must have no Vale warnings or errors. Vale checks the whole file, so leave alerts on unchanged text alone unless you are editing it.

Following is a sub-set of styles checked by Vale. Generate prose that follow these guidelines.

- Check claims stated without exceptions; keep absolute wording only when evidence supports it.
- Replace vague this or that references with the specific subject, then state what it does.
- Remove stock affirmations and state the actual point without celebratory framing.
- Replace generic adjective-and-noun combinations with a concrete description of the feature or behavior.
- Replace familiar AI-style cliches with specific facts about the system or task.
- Remove headings that announce the next section; use a heading that names its subject.
- Describe measurable behavior instead of judging a tool with human character traits.
- Describe what a tool checks or produces; do not imply that it thinks or understands.
- Replace human-like explanations assigned to systems with a direct account of their behavior.
- Say what a component contains or stores instead of claiming it "holds" an item.
- Explain what an identifier denotes, specifies, or references instead of saying it names something.
- Identify which processing stage handles a value or where the result is sent.
- Present the listed items or measured figures directly instead of announcing their count first.
- Remove polite sign-offs and end the document after its final useful fact.
- Replace casual judgments with a direct statement supported by a concrete reason.
- Use lowercase after a colon unless the next word is a proper noun.
- Remove conclusion announcements and end with the document's final point.
- Split a trailing consequence after a comma into a separate, direct statement.
- Replace participle-based consequence tails with a direct statement of the effect.
- State the positive claim directly instead of framing it as "not X, but Y."
- State the claim directly without adding a trailing negative contrast.
- Explain what a totality word rules out, or remove it when no contrast is stated.
- Remove wording that apologizes for or pre-defends a claim before stating it.
- State what ran out, failed, or slowed and give the relevant limit or quantity.
- Describe the challenges directly instead of using a formulaic despite-clause.
- Format literal double-hyphen command flags as code; use standard punctuation elsewhere.
- Replace em dash punctuation with a comma, period, or parentheses.
- Remove italics used only to stress ordinary words in a sentence.
- Remove a modifier that adds no meaning and keep the concrete noun it describes.
- Remove multiple empty modifiers and keep the concrete noun they describe.
- State which behavior the check rejects or allows instead of using enforcement imagery.
- Explain what the check missed and why, rather than describing it as evasion.
- Replace headings that announce an explanation with the actual topic.
- Open with the point itself rather than telling readers an explanation is coming.
- State a clear position or remove a hedge that implies unsupported balance.
- Make the claim directly without suggesting access to privileged information.
- Describe the cause and effect directly rather than saying one thing breeds another.
- State what a component contains or entails without using a carrying metaphor.
- State the doubt or effect directly rather than using a figurative casting verb.
- Say that validation passed instead of describing it as clearing a hurdle.
- State the work requirement directly instead of saying the work demands it.
- Avoid disguise metaphors ("disguised as", "masquerading as", "pretends to be", "under the guise of"). State what the thing is and how it differs from what it resembles.
- State the source of a result or the basis for a comparison directly.
- Describe what an operation returns or requires without using a wage metaphor.
- Avoid figurative "falls" ("falls short", "falls under the scope", "falls into this category", "falls through the cracks"). State the shortfall or the category directly.
- Say that a rule matches or reports a condition instead of saying it fires.
- Present the comparison or claim directly without saying it holds.
- Replace an idiom with the literal outcome or operation it describes.
- Explain how the mechanism changes an item instead of saying it keeps a state.
- Describe the literal operation, such as merging changes or routing a request.
- State what a feature adds or enables without saying it lends support.
- Identify where an item is defined or stored, such as a file or component.
- Describe the observable behavior instead of calling emphasis loud.
- Say that a system creates an identifier or requests a token.
- Explain which concrete object or operation a figurative noun represents.
- Identify the file that defines an item or the tool that writes it.
- State the measurable benefit or cost instead of using a payment metaphor.
- Give a measured count, or use a plain quantity such as a few or many.
- Describe the observable lack of activity instead of calling it quiet.
- Say which resource a component uses or which fallback it selects.
- Describe the dependency or mechanism instead of saying a feature rides on it.
- Describe the component's actual operation instead of using a figurative running verb.
- Avoid figurative "sees" ("sees heavy use", "saw a spike in", "2024 saw the introduction of"). Say who uses the feature or what changed.
- Avoid settlement metaphors ("settles the question", "once the dust settles", "settled into its final form"). Give the conclusion with its evidence, or describe the stable state.
- Specify the structure, format, dimensions, or pattern meant by the metaphor.
- State the literal relation, such as where a value is located or which component contains it.
- Say that a value remains unchanged or describe the behavior it avoids.
- State the effect or tradeoff directly instead of using a striking metaphor.
- State what reported the problem and when it was reported.
- Specify which records or values the operation removes or replaces.
- Describe data movement literally by stating where it is sent or copied.
- Say that input matches a condition instead of saying it trips a rule.
- State the result or benefit directly instead of calling it a win.
- Describe what something does or costs instead of judging its value.
- Remove intensifiers that add no evidence or precision to the sentence.
- Delete stock phrases that add no information and leave the sentence's meaning unchanged.
- Replace unnecessarily formal terms with plain words such as use, help, or start.
- Remove formal transitions or replace them with a simple connector between points.
- Say what was merged, added, or combined, and identify where each part went.
- Describe the literal change instead of using a growth metaphor.
- Remove throat-clearing uncertainty and state the supported point directly.
- Address the issue directly or remove the empty acknowledgment.
- Use the configured spelling or compound form consistently across the document.
- Complete the comparison with than and identify the baseline being compared.
- State what happened and identify the next concrete step.
- Fold a noun-phrase label into the sentence that gives the actual explanation.
- Remove announcements about a list and present its contents directly.
- Replace promotional headings with neutral headings that describe the topic.
- Remove comments about the text itself or replace them with useful information.
- Remove emphatic closing lines or integrate their factual point into nearby prose.
- Replace dramatic closing headings with headings that describe their section.
- State what stopped or was preserved without using a death metaphor.
- Describe the actual operation, such as passing a value or depending on a component.
- Write the identifier itself or specify which identifier the sentence refers to.
- State the point directly instead of using a story-like transition.
- Negate the verb directly instead of placing no before its object.
- Negate the verb once, then state the action that still occurs.
- State who performs the action instead of announcing an absence.
- Avoid scope changes written as nouns ("the widening", "the narrowing", "the tightening"). Make the changed rule the subject and say what it matches now.
- Rewrite stacked nouns as a phrase that makes their relationships clear.
- Replace a generic opening with the specific point of the paragraph.
- State that the outcome follows from the design instead of calling it inevitable.
- Replace flagged terms with specific wording or common alternatives.
- Replace flagged verbs with direct verbs that describe the action.
- Combine clipped parallel sentences or vary their structure to improve flow.
- Remove a trailing participle phrase or replace it with a concrete result.
- State what an item does or what it is for instead of calling it the point.
- Replace promotional praise with neutral wording and verifiable details.
- Put the claim first and remove the "What ... is" sentence frame.
- Specify the actual safeguard or remove the precautionary cliche.
- State what connects and explain the reason for the connection.
- Remove restatement phrases or combine both cases into the sentence with the point.
- Remove rhetorical flourishes or rewrite them as direct statements.
- State the point directly instead of posing and answering a rhetorical question.
- Make the scope the subject of its own sentence rather than a fronted label.
- Rewrite the passage so it works without references to other parts of the text.
- Replace semicolons with periods when two independent sentences read more clearly.
- Use a natural transition or present the steps as an actual list.
- Replace inflated serves-as wording with is or are.
- Remove empty noun-and-copula openings and start with the actual claim.
- Use a specific action or object instead of a vague delivery verb.
- Vary repeated sentence openings or combine the statements into one.
- Remove one hedge or replace stacked uncertainty with a measured figure.
- Describe the actual mechanism or advantage without strategy buzzwords.
- State what the subject does without inventing an alternative position.
- Present the content instead of narrating what the section will cover.
- Remove a label that repeats the clause before it.
- Remove automatic praise that sounds insincere or unrelated to the facts.
- Lead with the subject, then mention the tool used to perform the action.
- Avoid "all" or "every" on the object ("handles all edge cases", "covers every scenario"). List the cases checked or drop the quantifier.
- Avoid "All" or "Every" as the subject ("All inputs are validated", "All tests pass"). List the cases checked or drop the quantifier.
- Explain the subject directly instead of announcing that it will be unpacked.
- Remove artificial urgency or state the concrete deadline, risk, or cost.
- Identify the source of an attributed claim or remove the attribution.
- Restructure a series of exactly three parallel verbs or change its item count.
- Vary paragraphs that contain multiple three-verb lists.
- Remove wrap-up sections or rename them to describe the actual topic.



