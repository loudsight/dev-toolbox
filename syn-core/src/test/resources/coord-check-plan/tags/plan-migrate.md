# Coordinator plan

**Handover 2026-11-25** fixture for coord-migrate-entries.

## Open items

- [ ] retry the gate (fixture; 2026-11-25)

## Entries

| id | goal | tree | status | sha | verify | next action | serves | class | why | modules | blocked-by |
|---|---|---|---|---|---|---|---|---|---|---|---|
| T-L | enabler work that fixes a \| b and keeps going well past sixty characters in total | wt/agent-1 | ready | - | `mvn -o verify` | dispatch, reviewer: none | obj-revenue | enabler | owner 2026-11-20 | mod-a | - |
| T-T | tooling work | - | blocked | - | mvn | wait | none | tooling | - | - | T-L |
| T-OLD | short legacy row | - | landed | abc1234 |

## Decisions

Trailing text, kept byte for byte.
