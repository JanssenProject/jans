# AGENTS.md - Janssen Documentation

These rules apply to all files under `docs/` and to any prose, guides, or `README.md` files written elsewhere in the repository.

## Contribution and Formatting Reference

Consult [CONTRIBUTING.md](CONTRIBUTING.md) before writing or editing documentation:

- Follow [Documentation Style Guide](CONTRIBUTING.md#documentation-style-guide) for page setup, Title Case headings, tags (max 6, lowercase, single-word), lists, tables, relative `.md` links, and the `replace-janssen-version` release marker.
- Use the [Glossary of Terms](CONTRIBUTING.md#glossary-of-terms) (`Janssen Project`, `Janssen Server`, `jans-auth-server`) consistently.
- Link to [Service Commands](https://jans.io/docs/vm-ops/checking-service-status/) instead of hardcoding OS-specific service restart or status commands.

## Verification and Validation

- Verify every command, flag, property name, endpoint, and default value against the source code or a running server. Do not guess.
- Write only what the reader needs to complete the task. Omit intros that restate the title and omit closing summaries.
- Test rendering locally with Zensical when modifying `docs/` (see [testing documentation](contribute/testing.md#contributing-to-the-documentation)).
- Run `vale <changed files>` from the repository root (uses `.vale.ini` and `.github/vale/styles/Jans`). Fix alerts on lines you changed; leave unrelated existing text alone. An alert may stay when the flagged word is the exact technical term.

## Writing Style Rules

Write direct, specific, verifiable prose. Avoid patterns that mark machine-generated text.

### Core Rules

1. **No em dashes.** Never use the em dash character in prose. Use a comma, semicolon, colon, period, or parentheses, or split the sentence.
2. **No unsourced statistics.** Every number must be real and attributable to source code, logs, or a named reference.
3. **No parenthetical clarifications in headings.** Keep headings concise and direct.
4. **No intensifiers.** Cut words like `extremely`, `dramatically`, `exceptionally`, `significantly`, `incredibly`, `remarkably`, `truly`, `absolutely`, and `literally`. Replace them with the measured fact.
5. **No hollow statements.** End every claim with a concrete, verifiable detail, or delete the sentence.
6. **No repeated talking points.** State each point once.
7. **Vary structure.** Avoid three consecutive sections or paragraphs with identical layout, uniform 3-4 sentence paragraphs, or monotone 15-20 word sentences.
8. **Reference without narrating.** Omit `as discussed above` or `as we will see`. Make the connection and move on.
9. **No performative urgency.** Include a concrete consequence (deadline, failure mode, or breaking change) or cut the urgency.
10. **No scare quotes on normal words.** Use quotation marks only for exact quotes from a named source or literal UI/config strings.
11. **No filler phrases.** Omit openers and closers like `In today's world`, `It's important to note`, `When it comes to`, `At the end of the day`, `In conclusion`, and `To sum up`.
12. **Never start with `Whether you're` or `By [gerund]`.** Open on the subject or action directly.
13. **Write like an engineer, not a copywriter.** If a sentence could appear on a generic marketing page unchanged, delete it or anchor it to a specific file, command, flag, or behavior.
14. **No synthetic enthusiasm.** Do not use exclamation marks for emphasis or cheerleading.
15. **No weasel words or hedging overload.** Avoid `helps ensure`, `may be able to`, and `can potentially`. State what happens. Keep hedging markers (`may`, `might`, `could`, `probably`, `usually`) to at most three per paragraph, and only where behavior is genuinely conditional.
16. **No narrative, dramatic, or generic headings.** Headings must describe the section content technically, in Title Case per [CONTRIBUTING.md](CONTRIBUTING.md#headings).
17. **No fabricated scenarios, history, or attributions.** Never invent incident stories, dates, milestones, or quotes.
18. **No AI transition phrases.** Replace `Furthermore`, `Moreover`, `Notwithstanding`, `That being said`, `At its core`, `In essence`, and `It is worth noting that` with `also`, `and`, `but`, `however`, or `still`.
19. **No AI verbs.** Replace `delve`, `leverage`, `utilize`, `facilitate`, `foster`, `bolster`, `underscore`, `unveil`, metaphorical `navigate`, `streamline`, `endeavour`, `ascertain`, and `elucidate` with plain equivalents.
20. **No academic AI tells.** Replace `shed light on`, `pave the way for`, `a myriad of`, `a plethora of`, `paramount`, `pertaining to`, `prior to`, `subsequent to`, `in light of`, `with respect to`, `in terms of`, and `the fact that`.
21. **Quote sources accurately.** Match quoted text word for word, name the source, and format quotes longer than 15 words as a block quote.
22. **No research-process narration.** Report supported facts only. Do not write `could not be located`, `was not found`, or `no record was found`.
23. **Differentiate by root cause.** When contrasting two versions, components, or behaviors, name the exact part, version, config key, or mechanism that differs.
24. **Avoid contrasting parallelisms.** Do not overuse `It's not X, it's Y` or `The issue isn't X. The issue is Y` (limit to at most two per 500 words).

### Worked Examples

```text
Rule 1 (No em dashes):
WRONG: "The token — which is signed with RS256 — expires quickly."
RIGHT: "The token is signed with RS256 and expires after 3600 seconds."

Rule 4 (No intensifiers):
WRONG: "The new cache is significantly faster than the previous implementation."
RIGHT: "The Redis cache reduced token lookup latency from 45 ms to 4 ms."

Rule 5 (No hollow statements):
WRONG: "This setting has a major impact on cluster stability."
RIGHT: "Setting `maxConnections` below 10 drops concurrent OIDC token requests under load."

Rule 7 (Vary section structure):
WRONG: Three consecutive sections each opening with "In [version], [component] added [feature]. This affects [users]. Configure it via [file]."
RIGHT: Vary paragraph count, sentence length, and opening pattern across sections.

Rule 11 (No filler phrases):
WRONG: "In today's world, OAuth security is critical for modern applications."
RIGHT: "Janssen Auth Server requires PKCE (`S256`) for public clients."

Rule 13 (Engineer, not copywriter):
WRONG: "Users deserve a seamless and secure authentication experience."
RIGHT: "Enabling FIDO2 passwordless login removes password storage from `jans-auth-server`."

Rule 15 (No weasel words):
WRONG: "Disabling this flag may potentially affect token validation."
RIGHT: "Setting `validateTokenSignature` to `false` skips JWKS signature checks."

Rule 16 (No dramatic headings):
WRONG: "The Hidden Danger of Unbounded Token Lifetimes"
RIGHT: "Security Risks of Long-Lived Access Tokens"

Rule 23 (Root-cause differentiation):
WRONG: "Janssen 1.1+ is unaffected and uses the new backend."
RIGHT: "Janssen 1.1 replaced the in-memory session map with Redis-backed `SessionIdService`, preventing session loss on pod restart."
```

### Banned Words, Phrases, and Tells

Check drafts against these lists before finalizing.

#### Verbs and Plain Replacements

| Avoid | Use Instead |
| --- | --- |
| `delve` (into) | `explore`, `examine`, `look at` |
| `leverage` | `use`, `apply` |
| `utilize` / `utilise` | `use` |
| `facilitate` | `help`, `enable`, `support` |
| `foster` | `encourage`, `support`, `develop` |
| `bolster` | `strengthen`, `reinforce` |
| `underscore` | `highlight`, `stress` |
| `unveil` | `reveal`, `show`, `introduce` |
| `navigate` (metaphorical) | `manage`, `handle`, `work through` |
| `streamline` | `simplify` |
| `endeavour` | `try`, `attempt` |
| `ascertain` | `find out`, `determine` |
| `elucidate` | `explain`, `clarify` |

#### Adjectives, Intensifiers, and Metaphorical Nouns

- **Adjectives:** `robust`, `comprehensive`, `pivotal`, `crucial`, `vital`, `transformative`, `cutting-edge`, `groundbreaking`, `innovative`, `seamless`, `intricate`, `nuanced`, `multifaceted`, `holistic`
- **Intensifiers:** `extremely`, `dramatically`, `exceptionally`, `significantly`, `incredibly`, `remarkably`, `truly`, `absolutely`, `literally`, `basically`, `actually`, `clearly`, `obviously`, `quite`, `really`, `very`
- **Metaphorical nouns (literal use only):** `tapestry`, `symphony`, `beacon`, `realm`, `testament`, `landscape`, `ecosystem`

#### Transitions, Academic Tells, and Formulaic Phrases

| Avoid | Use Instead |
| --- | --- |
| `furthermore`, `moreover` | `also`, `and` |
| `notwithstanding`, `that being said` | `despite`, `however`, `still` |
| `at its core`, `in essence` | state directly |
| `to put it simply` | `in short` |
| `it is worth noting that` | `note that`, or state directly |
| `shed light on` | `clarify`, `explain` |
| `pave the way for` | `enable`, `allow` |
| `a myriad of`, `a plethora of` | `many`, `several` |
| `paramount` | `essential`, `critical` |
| `pertaining to`, `with respect to`, `in terms of` | `about`, `regarding`, `for` |
| `prior to` / `subsequent to` | `before` / `after` |
| `in light of` | `because of`, `given` |
| `the fact that` | `that`, or rewrite |

- **Inflated symbolism:** `provide a valuable insight`, `left an indelible mark`, `play a significant role in shaping`, `an unwavering commitment`, `open a new avenue`, `a stark reminder`, `gain a comprehensive understanding`, `serves as a testament`, `watershed moment`, `deeply rooted`

#### Heading Anti-Patterns

| Pattern | Bad Example | Good Replacement |
| --- | --- | --- |
| `The [Concept] Trap` | `The Initialization Trap` | `Token Initialization Errors in jans-auth-server` |
| `The [Adjective] [Noun]` | `The Hidden Danger` | `Session Loss After Unclean Pod Shutdown` |
| `Why [Action] [Dramatic Verb]` | `Why Misconfiguration Breaks Everything` | `How Invalid JWKS URLs Cause 500 Errors` |
| `[Noun]: The [Adjective] [Noun]` | `Encryption: The Hidden Trap` | `AES-256 Key Rotation in jans-config-api` |

#### Hallucinated Markup and Exclusion Zones

- **Zero tolerance for AI citation artifacts:** Remove any occurrence of `oaicite`, `contentReference`, `grok_card`, `attributableIndex`, or `turn0search0`.
- **Exclusion zones:** Literal UI directions (such as `Navigate to Configuration > Authentication`), exact source quotes, verbatim names/titles, and code or config snippets are valid and exempt from banned-word checks.
