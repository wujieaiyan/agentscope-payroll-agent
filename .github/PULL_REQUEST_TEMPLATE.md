## 变更说明

<!-- 说清为什么改，而不是改了什么；关联 issue / 规格段落。 -->

## 检查清单

- [ ] 全量测试绿（或已注明跳过项与原因）；
- [ ] 新增/修改行为有对应单测，异常分支按类型判断；
- [ ] 新表只有一份 MySQL 8 Flyway 迁移（`db/migration/common`）；新管理接口有权限码与审计；
- [ ] 平台包未新增对薪酬业务类型的依赖（ArchUnit R6），新增代码已声明所属工作台（平台 / 薪酬 / 治理）；
- [ ] 未引用冻结场景包 `devteam`（ArchUnit R7）；
- [ ] `mvn -pl payroll-tests -Dtest=ArchitectureRulesTest test` 通过；
- [ ] 文档已回写，无「待补」字样；
- [ ] 回滚步骤写清，可在一分钟内执行。

## 冻结基线变更

<!-- 如本 PR 新增/清理了 archunit_store 条目，在此说明：规则、条目、owner、到期日。 -->

无
