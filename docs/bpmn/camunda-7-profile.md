# Camunda 7 compatibility profile

The `camunda-7` profile translates these directives into the canonical model:

| Directive | Canonical field |
| --- | --- |
| `camunda:assignee` | assignee expression |
| `camunda:candidateUsers` | candidate-user expressions |
| `camunda:candidateGroups` | candidate-group expressions |
| `camunda:formKey` | task `formKey` (logical key resolved to a project FORM resource) |

Comma-separated candidates are trimmed, empty entries removed, and exact duplicates removed in source order. `${...}` uses Abada expression semantics, not Camunda EL semantics. Existing supported `camunda:class`, `camunda:topic`, and candidate-starter directives remain operational. `camunda:type="external"` is accepted next to `camunda:topic`; any other `camunda:type` fails deployment.

Unsupported execution directives such as `camunda:delegateExpression` fail deployment. So do the extension elements that change what a step does: `inputOutput`, `executionListener`, `taskListener`, `connector`, `field`, `formData`, `in`, `out` and `errorEventDefinition`. Metadata such as `camunda:formKey` is mapped to the canonical task form key; other unrecognized vendor metadata is a warning in compatibility mode and an error in strict mode.

