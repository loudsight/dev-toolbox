# Coordinator plan

**Handover 2026-11-20** fixture for coord-next.

## Open items

- [ ] nothing (fixture; 2026-11-20)

## Tasks

| id | goal | tree | status | sha | verify | next action | serves | class | why | modules | blocked-by |
|---|---|---|---|---|---|---|---|---|---|---|---|
| T-DONE | landed work | - | landed | 1234567 | mvn | - | obj-revenue | enabler | owner 2026-11-20 | webapps/done | - |
| T-RUN | running enabler | /tmp/t | running | - | mvn | wait | obj-revenue | enabler | owner 2026-11-20 | build/syn | - |
| T-NO | legacy row, no tags | - | ready | - | mvn | dispatch |
| T-U | utility work | - | ready | - | mvn | dispatch | obj-infra | owner-utility | - | modules/ledger | - |
| T-L2 | enabler in a running module | - | ready | - | mvn | dispatch | obj-revenue | enabler | owner 2026-11-20 | build/syn/syn-plugin-repo | - |
| T-DEP | enabler after T-RUN | - | ready | - | mvn | dispatch | obj-revenue | enabler | owner 2026-11-20 | webapps/b | T-RUN; T-DONE |
| T-O | enabler the owner holds | - | ready | - | mvn | dispatch | obj-revenue | enabler | owner 2026-11-20 | webapps/c | owner: approve the spend |
| T-L1 | enabler on the first step | - | ready | - | mvn | dispatch | step-pay | enabler | owner 2026-11-20 | webapps/a | - |
| T-X | expedite fix | - | ready | - | mvn | dispatch | obj-infra | expedite | T-RUN | platform/x | - |
