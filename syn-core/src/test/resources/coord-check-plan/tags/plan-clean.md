| id | goal | tree | status | sha | verify | next action | serves | class | why | modules | blocked-by |
|---|---|---|---|---|---|---|---|---|---|---|---|
| T-OLD | legacy landed row, no tags | - | landed | `abc1234` | mvn | none |
| T-DROP | legacy dropped row | - | dropped | - | - | none |
| T-L | enabler work | - | ready | - | mvn | dispatch | obj-revenue, step-gate | enabler | owner 2026-11-20 | syn-plugin-repo | - |
| T-T | tooling | - | blocked | - | mvn | wait | none | tooling | - | - | T-L |
| T-F | fixed date | - | ready | - | mvn | dispatch | obj-infra | fixed-date due 2026-12-31 est 3d |
| T-E | expedite | /tmp | running | - | mvn | wait | step-infra | `expedite` | see kb/plans/x.md |
| T-Q | quote | - | ready | - | mvn | dispatch | obj-revenue | enabler | per `retry the gate` |
| T-S | sha | - | ready | - | mvn | dispatch | obj-revenue | enabler | follows 742464e5 |
| T-R | row | - | ready | - | mvn | dispatch | obj-revenue | enabler | after T-L |
