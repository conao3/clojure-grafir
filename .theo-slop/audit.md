# Stage 1 evidence

At bb973fd, three runtime probes exposed incorrect results and two test cases deserve independent review. See audit.json for exact inputs, locations and checks for Stage 2.

| ID | Impact | Scope |
| --- | --- | --- |
| G1 | Raw isolated surrogates survive string tokenization. | JVM strings supplied directly to the lexer |
| G2 | Text inside a quoted parameter can change the response format. | Accept negotiation |
| G3 | The public parser retains a malformed media range. | Extra slash in subtype |
| T1 | Four malformed escapes exercise the same lexer path twice. | Preserve the remaining distinct cases |
| T2 | The timeout test cannot detect a subsequent mutation running. | The cancellation case already checks the trace |

The five stable namespaces expose 67 public vars. The snapshot records runtime argument lists. Both API snapshot suites ran in the baseline.

The scan covered the four modules, including private function references, repeated assertions and timing calls. No standalone dead function or wholly vacuous test was confirmed. Keep all six Thread/sleep sites and both pg_sleep sites. They exercise deadline consumption, cancellation, interruption or statement timeout. No victim sleep is a purge candidate.

All findings await independent verification. No implementation, test or workflow changed.
