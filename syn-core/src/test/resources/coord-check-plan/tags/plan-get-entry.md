# Coordinator plan

**Handover 2026-11-20** fixture for coord-get-entry.

## Open items

- [ ] retry the gate (fixture; 2026-11-20)

## Tasks

| id | goal | tree | status | sha | verify | next action | serves | class | why | modules | blocked-by |
|---|---|---|---|---|---|---|---|---|---|---|---|
| T-OLD | legacy row, no tags | - | ready | - | mvn | dispatch |
| T-L | enabler work | - | ready | - | `mvn -o verify` | dispatch | obj-revenue, step-gate, obj-infra | enabler | owner 2026-11-20 | syn-plugin-repo, backend-server | - |
| T-F | fixed date | - | blocked | - | mvn | wait | obj-infra | fixed-date due 2026-12-31 est 3d | - | - | T-L; T-GONE; owner: approve the spend; until: store approval |
| T-W | why missing | - | ready | - | mvn | dispatch | obj-revenue | enabler | - | - | - |
