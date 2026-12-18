package io.specferry.apps.server.admin;

import io.specferry.apps.server.auth.AuthSchema;
import io.specferry.contract.Product;
import io.specferry.core.model.ObjectDigest;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.policy.Action;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

/**
 * 实例管理命令。容器内经 {@code /opt/specferry/bin/admin <command>} 调用，也可用
 * {@code java -cp server.jar -Dloader.main=io.specferry.apps.server.admin.AdminTool
 * org.springframework.boot.loader.launch.PropertiesLauncher <command>} 直接运行。
 *
 * <p>命令退出码：0 成功，1 执行失败，2 用法错误，3 已有实例管理员，4 无法连接数据库。
 *
 * <p>{@code bootstrap}（docs/04 §1）：仅在尚无实例管理员时生成 32 字符一次性引导码，经自带 JDBC
 * 把 SHA-256 摘要与 24 小时有效期写入 {@code instance_bootstrap}（单行语义，重新签发先清后插），
 * 明文只打印到控制台一次。连接参数取环境变量：{@code SPECFERRY_DB_URL}（或回退
 * {@code SPRING_DATASOURCE_URL}）+ {@code SPRING_DATASOURCE_USERNAME}/{@code SPRING_DATASOURCE_PASSWORD}。
 */
public final class AdminTool {

    private static final String BUILD_INFO = "/META-INF/build-info.properties";

    /** 引导码有效期（docs/04 §1：一次性短期码）。 */
    static final Duration CODE_TTL = Duration.ofHours(24);

    /** 引导码长度与字母表（去除易混淆字符）。 */
    private static final int CODE_LENGTH = 32;
    private static final String CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghjkmnpqrstuvwxyz23456789";

    /** 引导码占位 SQL（单行语义：先清后插，docs/04 §2）。 */
    private static final String DELETE_BOOTSTRAP =
            "DELETE FROM " + AuthSchema.TABLE_INSTANCE_BOOTSTRAP;

    /* ---------------- seed-dev：可重复执行的联调开发数据 ---------------- */

    /** 固定 UUID v4，重复执行种子脚本时幂等（不随每次运行漂移）。 */
    static final String SEED_WORKSPACE_ID = "5f0c7a10-0001-4a01-8a01-000000000001";
    static final String SEED_PROJECT_ID = "5f0c7a10-0002-4a02-8a02-000000000002";
    static final String SEED_ADMIN_USER_ID = "5f0c7a10-0003-4a03-8a03-000000000003";
    static final String SEED_MEMBER_USER_ID = "5f0c7a10-0004-4a04-8a04-000000000004";
    static final String SEED_ADMIN_ROLE_ID = "5f0c7a10-0005-4a05-8a05-000000000005";
    static final String SEED_MEMBER_ROLE_ID = "5f0c7a10-0006-4a06-8a06-000000000006";
    static final String SEED_LINE_1_ID = "5f0c7a10-0007-4a07-8a07-000000000007";
    static final String SEED_LINE_2_ID = "5f0c7a10-0008-4a08-8a08-000000000008";

    static final String SEED_ADMIN_USERNAME = "admin";
    static final String SEED_MEMBER_USERNAME = "member";
    private static final String SEED_WORKSPACE_SLUG = "default";
    private static final String SEED_PROJECT_SLUG = "order-service";
    private static final String SEED_ROLE_READONLY = "readonly";

    /** 实例化供测试直接调用 {@link #run(String[], PrintStream, PrintStream, Map)}；CLI 走 {@link #main(String[])}。 */
    public AdminTool() {
    }

    public static void main(String[] args) {
        System.exit(new AdminTool().run(args, System.out, System.err));
    }

    int run(String[] args, PrintStream out, PrintStream err) {
        return run(args, out, err, System.getenv());
    }

    /**
     * 执行命令；环境变量经 {@code env} 注入（生产为 {@link System#getenv()}），集成测试据此直连 IT 库。
     */
    public int run(String[] args, PrintStream out, PrintStream err, Map<String, String> env) {
        String command = args.length == 0 ? "" : args[0];
        return switch (command) {
            case "version" -> {
                out.printf("%s %s (%s)%n", Product.NAME, Product.NAME_ZH, version());
                yield 0;
            }
            case "bootstrap" -> bootstrap(out, err, env);
            case "seed-dev" -> seedDev(out, err, env);
            default -> {
                err.println(usage());
                yield 2;
            }
        };
    }

    /** 生成一次性引导码；退出码 0 成功、3 已有实例管理员、4 无法连库、1 其他失败（docs/04 §1）。 */
    private int bootstrap(PrintStream out, PrintStream err, Map<String, String> env) {
        String url = env.getOrDefault("SPECFERRY_DB_URL", env.get("SPRING_DATASOURCE_URL"));
        String username = env.get("SPRING_DATASOURCE_USERNAME");
        String password = env.get("SPRING_DATASOURCE_PASSWORD");
        if (url == null || url.isBlank() || username == null || username.isBlank()) {
            err.println("bootstrap 缺少数据库连接参数：请设置 SPECFERRY_DB_URL（或 SPRING_DATASOURCE_URL）"
                    + "与 SPRING_DATASOURCE_USERNAME / SPRING_DATASOURCE_PASSWORD。");
            return 4;
        }
        try (Connection connection = DriverManager.getConnection(url, username, password)) {
            if (hasInstanceAdmin(connection)) {
                err.println("已有实例管理员，无需再次引导（docs/04 §1）。");
                return 3;
            }
            String code = generateCode();
            saveCode(connection, code);
            out.println(code);
            out.println("一次性引导码已生成：有效期 24 小时，兑换后立即失效；请立即保存，本码不会再次显示。");
            out.println("在工作台或 POST /api/v1/auth/bootstrap 提交 {code, username, password, displayName} 完成初始化。");
            return 0;
        } catch (SQLException e) {
            err.println("无法连接数据库或写入引导码失败：" + e.getMessage());
            err.println("请确认数据库可达、账号可用，且迁移（Flyway V1–V3）已执行。");
            return 4;
        }
    }

    /** 实例管理员判定：存在绑定内置 admin 角色的主体（与 BootstrapService 同一口径）。 */
    private static boolean hasInstanceAdmin(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(AuthSchema.SQL_HAS_INSTANCE_ADMIN)) {
            return rs.next() && rs.getInt(1) > 0;
        }
    }

    /** 单行语义：先清后插，写 SHA-256 摘要与 24 小时有效期。 */
    private static void saveCode(Connection connection, String code) throws SQLException {
        byte[] hash = Sha256Digest.of(code.getBytes(StandardCharsets.UTF_8)).bytes();
        try (Statement delete = connection.createStatement()) {
            delete.executeUpdate(DELETE_BOOTSTRAP);
        }
        try (PreparedStatement insert = connection.prepareStatement(AuthSchema.SQL_INSERT_BOOTSTRAP_CODE)) {
            insert.setBytes(1, hash);
            insert.setTimestamp(2, Timestamp.from(Instant.now().plus(CODE_TTL)));
            insert.executeUpdate();
        }
    }

    /** 32 字符随机码（SecureRandom，去除易混淆字符）。 */
    private static String generateCode() {
        SecureRandom random = new SecureRandom();
        StringBuilder builder = new StringBuilder(CODE_LENGTH);
        for (int i = 0; i < CODE_LENGTH; i++) {
            builder.append(CODE_ALPHABET.charAt(random.nextInt(CODE_ALPHABET.length())));
        }
        return builder.toString();
    }

    /**
     * 可重复执行的联调种子数据：管理员 A、仅 contract.read 的成员 B、已登记项目 P 与两条空协作线
     * L1/L2。密码经环境变量注入（{@code SPECFERRY_SEED_ADMIN_PASSWORD} /
     * {@code SPECFERRY_SEED_MEMBER_PASSWORD}），不写进脚本；重复执行覆盖账号密码与角色绑定，
     * 已存在的协作线水位不受影响。
     *
     * @return 0 成功；2 缺少参数；4 数据库不可用或写入失败
     */
    private int seedDev(PrintStream out, PrintStream err, Map<String, String> env) {
        String url = seedDbUrl(env);
        String username = env.getOrDefault("SPECFERRY_DB_USERNAME",
                env.get("SPRING_DATASOURCE_USERNAME"));
        String password = env.getOrDefault("SPECFERRY_DB_PASSWORD",
                env.get("SPRING_DATASOURCE_PASSWORD"));
        String adminPassword = env.get("SPECFERRY_SEED_ADMIN_PASSWORD");
        String memberPassword = env.get("SPECFERRY_SEED_MEMBER_PASSWORD");
        if (isBlank(url) || isBlank(username) || adminPassword == null || memberPassword == null) {
            err.println("seed-dev 缺少参数：需要 SPECFERRY_DB_URL（或 SPRING_DATASOURCE_URL）、"
                    + "数据库账号密码，以及 SPECFERRY_SEED_ADMIN_PASSWORD / SPECFERRY_SEED_MEMBER_PASSWORD。");
            return 2;
        }
        PasswordEncoder encoder = Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8();
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        try (Connection connection = DriverManager.getConnection(url, username, password)) {
            connection.setAutoCommit(false);
            try {
                seedUser(connection, UUID.fromString(SEED_ADMIN_USER_ID), "管理员",
                        SEED_ADMIN_USERNAME, encoder.encode(adminPassword), now);
                seedUser(connection, UUID.fromString(SEED_MEMBER_USER_ID), "只读成员",
                        SEED_MEMBER_USERNAME, encoder.encode(memberPassword), now);
                seedWorkspace(connection, UUID.fromString(SEED_WORKSPACE_ID), SEED_WORKSPACE_SLUG);
                seedWorkspaceMember(connection, UUID.fromString(SEED_WORKSPACE_ID),
                        UUID.fromString(SEED_ADMIN_USER_ID), now);
                seedWorkspaceMember(connection, UUID.fromString(SEED_WORKSPACE_ID),
                        UUID.fromString(SEED_MEMBER_USER_ID), now);
                seedRole(connection, UUID.fromString(SEED_ADMIN_ROLE_ID),
                        UUID.fromString(SEED_WORKSPACE_ID), AuthSchema.ROLE_ADMIN);
                for (Action action : Action.values()) {
                    seedRoleAction(connection, UUID.fromString(SEED_ADMIN_ROLE_ID), action.code());
                }
                seedRole(connection, UUID.fromString(SEED_MEMBER_ROLE_ID),
                        UUID.fromString(SEED_WORKSPACE_ID), SEED_ROLE_READONLY);
                seedRoleAction(connection, UUID.fromString(SEED_MEMBER_ROLE_ID), Action.CONTRACT_READ.code());
                seedRoleBinding(connection, UUID.fromString(SEED_WORKSPACE_ID),
                        UUID.fromString(SEED_ADMIN_USER_ID), UUID.fromString(SEED_ADMIN_ROLE_ID));
                seedRoleBinding(connection, UUID.fromString(SEED_WORKSPACE_ID),
                        UUID.fromString(SEED_MEMBER_USER_ID), UUID.fromString(SEED_MEMBER_ROLE_ID));
                seedProject(connection, UUID.fromString(SEED_PROJECT_ID),
                        UUID.fromString(SEED_WORKSPACE_ID), SEED_PROJECT_SLUG,
                        UUID.fromString(SEED_ADMIN_USER_ID));
                seedLine(connection, UUID.fromString(SEED_PROJECT_ID),
                        UUID.fromString(SEED_LINE_1_ID), "main");
                seedLine(connection, UUID.fromString(SEED_PROJECT_ID),
                        UUID.fromString(SEED_LINE_2_ID), "probe");
                connection.commit();
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            }
            out.println("seed-dev 完成（开发联调固定数据）：");
            out.println("  workspaceId=" + SEED_WORKSPACE_ID);
            out.println("  projectId=" + SEED_PROJECT_ID);
            out.println("  adminUsername=" + SEED_ADMIN_USERNAME);
            out.println("  memberUsername=" + SEED_MEMBER_USERNAME);
            out.println("  lineId L1=" + SEED_LINE_1_ID + " (main)");
            out.println("  lineId L2=" + SEED_LINE_2_ID + " (probe)");
            return 0;
        } catch (SQLException e) {
            err.println("seed-dev 失败：" + e.getMessage());
            return 4;
        }
    }

    private static String seedDbUrl(Map<String, String> env) {
        String url = env.get("SPECFERRY_DB_URL");
        return isBlank(url) ? env.get("SPRING_DATASOURCE_URL") : url;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static byte[] uuidBytes(UUID uuid) {
        return ByteBuffer.allocate(16)
                .putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits())
                .array();
    }

    private static void seedUser(Connection connection, UUID userId, String displayName,
            String username, String passwordHash, LocalDateTime now) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement(
                "INSERT INTO " + AuthSchema.TABLE_USER_ACCOUNT + "(id, display_name, state, created_at)"
                        + " VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE display_name = VALUES(display_name),"
                        + " state = VALUES(state)")) {
            update.setBytes(1, uuidBytes(userId));
            update.setString(2, displayName);
            update.setString(3, AuthSchema.STATE_ACTIVE);
            update.setTimestamp(4, Timestamp.valueOf(now));
            update.executeUpdate();
        }
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO " + AuthSchema.TABLE_IDENTITY
                        + "(user_id, issuer, subject, password_hash) VALUES (?, ?, ?, ?)"
                        + " ON DUPLICATE KEY UPDATE password_hash = VALUES(password_hash)")) {
            insert.setBytes(1, uuidBytes(userId));
            insert.setString(2, AuthSchema.ISSUER_LOCAL);
            insert.setString(3, username);
            insert.setString(4, passwordHash);
            insert.executeUpdate();
        }
    }

    private static void seedWorkspace(Connection connection, UUID workspaceId, String slug)
            throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO " + AuthSchema.TABLE_WORKSPACE + "(id, slug, state) VALUES (?, ?, ?)"
                        + " ON DUPLICATE KEY UPDATE state = VALUES(state)")) {
            insert.setBytes(1, uuidBytes(workspaceId));
            insert.setString(2, slug);
            insert.setString(3, AuthSchema.STATE_ACTIVE);
            insert.executeUpdate();
        }
    }

    private static void seedWorkspaceMember(Connection connection, UUID workspaceId, UUID userId,
            LocalDateTime now) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO " + AuthSchema.TABLE_WORKSPACE_MEMBER
                        + "(workspace_id, user_id, state, joined_at) VALUES (?, ?, ?, ?)"
                        + " ON DUPLICATE KEY UPDATE state = VALUES(state)")) {
            insert.setBytes(1, uuidBytes(workspaceId));
            insert.setBytes(2, uuidBytes(userId));
            insert.setString(3, AuthSchema.STATE_ACTIVE);
            insert.setTimestamp(4, Timestamp.valueOf(now));
            insert.executeUpdate();
        }
    }

    private static void seedRole(Connection connection, UUID roleId, UUID workspaceId, String code)
            throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO " + AuthSchema.TABLE_ROLE + "(workspace_id, id, code, builtin)"
                        + " VALUES (?, ?, ?, TRUE) ON DUPLICATE KEY UPDATE code = VALUES(code)")) {
            insert.setBytes(1, uuidBytes(workspaceId));
            insert.setBytes(2, uuidBytes(roleId));
            insert.setString(3, code);
            insert.executeUpdate();
        }
    }

    private static void seedRoleAction(Connection connection, UUID roleId, String action)
            throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO " + AuthSchema.TABLE_ROLE_ACTION + "(role_id, action) VALUES (?, ?)"
                        + " ON DUPLICATE KEY UPDATE action = VALUES(action)")) {
            insert.setBytes(1, uuidBytes(roleId));
            insert.setString(2, action);
            insert.executeUpdate();
        }
    }

    private static void seedRoleBinding(Connection connection, UUID workspaceId, UUID userId,
            UUID roleId) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO " + AuthSchema.TABLE_ROLE_BINDING
                        + "(workspace_id, subject_type, subject_id, scope_type, scope_id, role_id, expires_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, NULL)"
                        + " ON DUPLICATE KEY UPDATE role_id = VALUES(role_id)")) {
            insert.setBytes(1, uuidBytes(workspaceId));
            insert.setString(2, AuthSchema.SUBJECT_TYPE_USER);
            insert.setBytes(3, uuidBytes(userId));
            insert.setString(4, AuthSchema.SCOPE_TYPE_WORKSPACE);
            insert.setBytes(5, uuidBytes(workspaceId));
            insert.setBytes(6, uuidBytes(roleId));
            insert.executeUpdate();
        }
    }

    private static void seedProject(Connection connection, UUID projectId, UUID workspaceId,
            String slug, UUID ownerId) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO " + AuthSchema.TABLE_PROJECT
                        + "(id, workspace_id, slug, state, owner_id) VALUES (?, ?, ?, ?, ?)"
                        + " ON DUPLICATE KEY UPDATE slug = VALUES(slug), state = VALUES(state)")) {
            insert.setBytes(1, uuidBytes(projectId));
            insert.setBytes(2, uuidBytes(workspaceId));
            insert.setString(3, slug);
            insert.setString(4, AuthSchema.STATE_ACTIVE);
            insert.setBytes(5, uuidBytes(ownerId));
            insert.executeUpdate();
        }
    }

    private static void seedLine(Connection connection, UUID projectId, UUID lineId, String name)
            throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO project_line(project_id, line_id, name, head_rev, root_hash)"
                        + " VALUES (?, ?, ?, 0, ?)"
                        + " ON DUPLICATE KEY UPDATE name = VALUES(name)")) {
            insert.setBytes(1, uuidBytes(projectId));
            insert.setBytes(2, uuidBytes(lineId));
            insert.setString(3, name);
            insert.setBytes(4, ObjectDigest.emptyRoot().bytes());
            insert.executeUpdate();
        }
    }

    private static String usage() {
        return """
                用法：admin <command>

                命令：
                  version      输出版本
                  bootstrap    首次安装时生成一次性引导码（24 小时有效，兑换后失效）
                  seed-dev     写入可重复执行的联调固定数据（管理员/只读成员、项目与两条空协作线）
                """;
    }

    private static String version() {
        try (InputStream in = AdminTool.class.getResourceAsStream(BUILD_INFO)) {
            if (in == null) {
                return "dev";
            }
            Properties properties = new Properties();
            properties.load(in);
            return properties.getProperty("build.version", "dev");
        } catch (IOException e) {
            return "dev";
        }
    }
}
