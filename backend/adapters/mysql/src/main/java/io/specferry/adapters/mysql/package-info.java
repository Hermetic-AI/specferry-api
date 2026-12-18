/**
 * MySQL 适配。
 *
 * <p>承载 docs/01 §4 的表与事务：revision 存储、幂等变更集、投影与 outbox，全部走 JDBC 事务；
 * 同项目按 line 串行分配 revision，数据库事务不得保持到 Git 网络操作结束。
 *
 * <p>数据库迁移脚本在 {@code src/main/resources/db/migration}，随本模块进入 classpath，由 Flyway 在应用启动时执行。
 * 约定：InnoDB、utf8mb4、UTC DATETIME(6)、ID 为 BINARY(16)（小写规范 UUID v4）。
 * 历史清理保护发布版本、有效基线、未完成任务及审计所需版本。
 */
package io.specferry.adapters.mysql;
