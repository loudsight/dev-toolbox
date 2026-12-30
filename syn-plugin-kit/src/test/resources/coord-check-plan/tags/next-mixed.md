# Coordinator plan

**Handover 2026-11-20** fixture for coord-next.

## Open items

- [ ] nothing (fixture; 2026-11-20)

## Tasks

| id | status | class | serves | modules | blocked-by | sha | title | entry |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| T-DONE | landed | enabler | obj-revenue | webapps/done | - | 1234567 | landed work | entries/T-DONE.md |
| T-RUN | running | enabler | obj-revenue | build/syn | - | - | running enabler | entries/T-RUN.md |
| T-NO | ready | - | - | - | - | - | legacy row, no tags | entries/T-NO.md |
| T-U | ready | owner-utility | obj-infra | modules/ledger | - | - | utility work | entries/T-U.md |
| T-L2 | ready | enabler | obj-revenue | build/syn/syn-plugin-repo | - | - | enabler in a running module | entries/T-L2.md |
| T-DEP | ready | enabler | obj-revenue | webapps/b | T-RUN; T-DONE | - | enabler after T-RUN | entries/T-DEP.md |
| T-O | ready | enabler | obj-revenue | webapps/c | owner: approve the spend | - | enabler the owner holds | entries/T-O.md |
| T-L1 | ready | enabler | step-pay | webapps/a | - | - | enabler on the first step | entries/T-L1.md |
| T-X | ready | expedite | obj-infra | platform/x | - | - | expedite fix | entries/T-X.md |
