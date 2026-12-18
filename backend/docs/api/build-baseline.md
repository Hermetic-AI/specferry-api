# 构建警告基线（P2-05）

记录本次清理的编译/构建警告与基线验证结果（Spring Boot 3.5.16、Micrometer 1.15.12、
实际解析的 Jackson 2.21.4，Gradle Wrapper 见 `gradle/wrapper/gradle-wrapper.properties`）。
清理后实际执行 `./gradlew --offline checkLayering --warning-mode all --no-daemon` 与完整
`./gradlew --offline build --warning-mode all --no-daemon`，未再出现 Gradle 10 弃用或编译警告。

## 已清理

### 1. `core:model` — `CanonicalJson` 使用 Jackson 过时 API

- 位置：`core/model/src/main/java/io/specferry/core/model/CanonicalJson.java`
- 过时调用：`JsonNode.fields()`（Jackson 2.19 起标记 `@Deprecated`，由 `JsonNode.properties()` 取代；
  在 2.19.4 与项目实际解析的 2.21.4 中均确认仅此方法被弃用）。
- 处理：改为 `for (Map.Entry<String, JsonNode> entry : node.properties())`，键仍按 `String` 自然序放入 `TreeMap`，
  与 RFC 8785 的 UTF-16 代码单元序完全一致；不改变任何字节输出。
- 核验：`JsonNode.properties()` 在 Jackson 2.19.4 与 2.21.4 中均返回 `Set<Map.Entry<String, JsonNode>>`
  （`ObjectNode` 覆盖实现），现有 RFC 8785 相关测试无需改动即可通过。
- 其余 `CanonicalJson` 使用的方法（`isTextual`/`textValue`/`isNumber`/`booleanValue`/`getNodeType`/`isIntegralNumber`/
  `canConvertToLong`/`isFloatingPointNumber`/`doubleValue`）在 Jackson 2.19.4 与 2.21.4 中均未弃用。

### 2. `adapters:mysql` 测试 — `JdbcSyncStoreTest` unchecked / rawtypes 警告

- 位置：`adapters/mysql/src/test/java/io/specferry/adapters/mysql/JdbcSyncStoreTest.java`
- 原因：Mockito 打桩 `JdbcTemplate.query(sql, any(RowMapper.class), ...)` 时使用原始类型 `RowMapper.class`，
  触发 unchecked method invocation / unchecked assignment 警告；部分测试方法已有方法级 `@SuppressWarnings("unchecked")`，
  但 `stubBindingLookup`、`stubRunLookup` 等公共辅助方法未覆盖。
- 处理：在测试类上统一声明 `@SuppressWarnings({"unchecked", "rawtypes"})`，不改变测试行为与断言。
- 后续可选优化（不在本次范围）：用 `ArgumentMatchers.<RowMapper<Object>>any()` 替代原始 `RowMapper.class` 以去掉抑制注解。

## 已清理（续）

### 3. Gradle 10 弃用：`Task.project` 在执行期访问

- 位置：根 `build.gradle` 的 `checkLayering` 任务（原在 `doLast` 中调用 `project.configurations.findByName(...)`）。
- 处理：在配置阶段捕获可解析的 `Configuration` 列表，`doLast` 只遍历捕获结果；不改变分层校验语义与输出。
- 核验：`./gradlew --offline checkLayering --warning-mode all --no-daemon` 无弃用警告。

## 基线结论

- `archivesName`、依赖声明、模块脚本均未发现其他 Gradle 10 弃用写法；本次未升级依赖。
- 实际执行完整 `./gradlew --offline build --warning-mode all --no-daemon`，仅剩 JVM 自身的
  `Sharing is only supported for boot loader classes...` 提示，无项目构建/编译/弃用警告。
- 后续升级 Gradle/Spring Boot 主版本时，继续以 `--warning-mode all` 作为合入门禁。
