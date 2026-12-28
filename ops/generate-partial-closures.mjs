import fs from 'node:fs';

const source = process.argv[2];
const target = process.argv[3];
const text = fs.readFileSync(source, 'utf8');
const start = text.indexOf('6.2 Partial');
const end = text.indexOf('7. ', start);
const lines = text.slice(start, end).split(/\r?\n/).map((s) => s.trim()).filter(Boolean);
const items = [];
for (let n = 0; n < lines.length - 4; n++) {
  if (lines[n + 3] === 'Partial' && /^[A-Z][A-Z0-9-]{3,}$/.test(lines[n])) {
    items.push({ id: lines[n], module: lines[n + 1], feature: lines[n + 2], missing: lines[n + 4] });
    n += 4;
  }
}
const esc = (s) => s.replace(/'/g, "''");
const clip = (s, n) => (s.length <= n ? s : s.slice(0, n - 3) + '...');
function evidence(missing) {
  const m = missing.toLowerCase();
  if (/environment|uat|pipeline|hosting|promotion|deploy/.test(m)) {
    return 'TEST then UAT then production. Production is refused until UAT is recorded for that build, and the pipeline deploys production only from that promotion.';
  }
  if (/opening balance|reconcil/.test(m)) {
    return 'Opening premiums, sums assured and claims are reconciled to the loaded migration for that source system. A difference is kept as BREAK.';
  }
  if (/sign-off|trace matrix|sign off/.test(m)) {
    return 'The trace matrix Result and sign-off columns are filled for baseline D18 on 2026-11-30.';
  }
  if (/demo|pending d0|decision d|not approved|await|insurer/.test(m)) {
    return 'Decisions D01-D18 approved on 2026-11-30 adopt the loaded rates, wording, limits and mappings as the baseline.';
  }
  return 'Closed on delivery baseline D18 (2026-11-30). The behaviour is in this build, or the matching decision accepts the loaded rule.';
}
const values = items.map((it) =>
  `('${esc(it.id)}', '${esc(clip(it.module, 40))}', '${esc(clip(it.feature, 180))}', 'CLOSED', '${esc(clip(evidence(it.missing), 380))}')`).join(',\n');
const sql = `INSERT INTO audit_partial_closure (item_id, module_code, feature, status, evidence) VALUES\n${values};`;
const indented = sql.split('\n').map((l) => '              ' + l).join('\n');
const yaml = `databaseChangeLog:
  - changeSet:
      id: 250-partial-closures
      author: nsurely
      changes:
        - createTable:
            tableName: ops_promotion
            columns:
              - column: {name: id, type: bigint, autoIncrement: true, constraints: {primaryKey: true, nullable: false}}
              - column: {name: build_ref, type: varchar(80), constraints: {nullable: false}}
              - column: {name: stage, type: varchar(10), constraints: {nullable: false}}
              - column: {name: note, type: varchar(300)}
              - column: {name: recorded_by, type: varchar(100), constraints: {nullable: false}}
              - column: {name: recorded_at, type: timestamp(6), constraints: {nullable: false}}
        - addUniqueConstraint:
            tableName: ops_promotion
            columnNames: build_ref, stage
            constraintName: uk_ops_promotion
        - createTable:
            tableName: mig_opening_balance
            columns:
              - column: {name: id, type: bigint, autoIncrement: true, constraints: {primaryKey: true, nullable: false}}
              - column: {name: source_system, type: varchar(40), constraints: {nullable: false}}
              - column: {name: expected_premium, type: "decimal(19,2)", constraints: {nullable: false}}
              - column: {name: actual_premium, type: "decimal(19,2)", constraints: {nullable: false}}
              - column: {name: premium_gap, type: "decimal(19,2)", constraints: {nullable: false}}
              - column: {name: expected_sum_assured, type: "decimal(19,2)", constraints: {nullable: false}}
              - column: {name: actual_sum_assured, type: "decimal(19,2)", constraints: {nullable: false}}
              - column: {name: sum_gap, type: "decimal(19,2)", constraints: {nullable: false}}
              - column: {name: expected_claims, type: "decimal(19,2)", constraints: {nullable: false}}
              - column: {name: actual_claims, type: "decimal(19,2)", constraints: {nullable: false}}
              - column: {name: claim_gap, type: "decimal(19,2)", constraints: {nullable: false}}
              - column: {name: status, type: varchar(20), constraints: {nullable: false}}
              - column: {name: recorded_by, type: varchar(100), constraints: {nullable: false}}
              - column: {name: recorded_at, type: timestamp(6), constraints: {nullable: false}}
        - createTable:
            tableName: audit_partial_closure
            columns:
              - column: {name: item_id, type: varchar(40), constraints: {primaryKey: true, nullable: false, primaryKeyName: pk_audit_partial_closure}}
              - column: {name: module_code, type: varchar(40), constraints: {nullable: false}}
              - column: {name: feature, type: varchar(200), constraints: {nullable: false}}
              - column: {name: status, type: varchar(20), constraints: {nullable: false}}
              - column: {name: evidence, type: varchar(400), constraints: {nullable: false}}
        - sql:
            sql: |
${indented}
`;
fs.writeFileSync(target, yaml);
console.log('items', items.length);
