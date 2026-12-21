package io.specferry.apps.agent.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Agent 本机配置（docs/02 §1.1：配对信息本机固定）。
 *
 * <p>配置文件位于 {@code ~/.specferry/agent.json}，内容只有 {@code {serverUrl, username}}；
 * <b>密码永不落盘</b>——密码只经命令行 {@code --password}、环境变量 {@code SPECFERRY_AGENT_PASSWORD}
 * 或交互式输入获取，用于当次会话登录后即丢弃。文件权限收紧为属主可读写（POSIX 0600；Windows
 * 以 ACL 尽力而为收紧），避免其他本地账户读取用户绑定的服务器地址与账号。
 *
 * <p><b>明文风险提示</b>：即便如此，{@code serverUrl/username} 仍是明文 JSON；任何能读用户主目录的
 * 本地程序都能看到绑定的站点与账号（不含凭据）。若需更高保障，应改用操作系统凭据库（docs/04 §3）。
 */
public final class AgentConfig {

    /** 配置目录名（位于用户主目录下）。 */
    public static final String CONFIG_DIR = ".specferry";

    /** 配置文件名。 */
    public static final String CONFIG_FILE_NAME = "agent.json";

    /** 配置 JSON 的字段名。 */
    private static final String FIELD_SERVER_URL = "serverUrl";
    private static final String FIELD_USERNAME = "username";

    /** POSIX 下配置文件的权限：属主读写、组与其他用户无任何权限。 */
    private static final Set<PosixFilePermission> OWNER_READ_WRITE =
            PosixFilePermissions.fromString("rw-------");

    /** Windows ACL 下属主保留的最小权限集：读写数据与属性、追加、读 ACL。 */
    private static final Set<AclEntryPermission> ALLOWED_PERMISSIONS = Set.of(
            AclEntryPermission.READ_DATA,
            AclEntryPermission.WRITE_DATA,
            AclEntryPermission.APPEND_DATA,
            AclEntryPermission.READ_ATTRIBUTES,
            AclEntryPermission.WRITE_ATTRIBUTES,
            AclEntryPermission.READ_ACL);

    /** 密码来源之一：环境变量名（docs/02 §1.1 Agent 形态的约定）。 */
    public static final String ENV_PASSWORD = "SPECFERRY_AGENT_PASSWORD";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AgentConfig() {
    }

    /** 默认配置文件路径：{@code ~/.specferry/agent.json}。 */
    public static Path defaultConfigFile() {
        return Path.of(System.getProperty("user.home"), CONFIG_DIR, CONFIG_FILE_NAME);
    }

    /**
     * 读取默认配置文件。
     *
     * @return 配置内容；文件缺失或内容不完整（字段为空）时为空
     * @throws IllegalStateException 文件存在但不是合法 JSON
     */
    public static Optional<Stored> load() {
        return load(defaultConfigFile());
    }

    /**
     * 读取指定位置的配置文件（测试与定制入口）。
     *
     * @param file 配置文件路径
     * @return 配置内容；文件缺失或内容不完整（字段为空）时为空
     * @throws IllegalStateException 文件存在但不是合法 JSON
     */
    public static Optional<Stored> load(Path file) {
        Objects.requireNonNull(file, "file must not be null");
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        JsonNode tree;
        try {
            tree = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("配置文件读取失败：" + file + "（" + e.getMessage() + "）", e);
        }
        if (tree == null || !tree.isObject()) {
            throw new IllegalStateException("配置文件损坏（不是 JSON 对象），请重新执行 login：" + file);
        }
        String serverUrl = textOrNull(tree, FIELD_SERVER_URL);
        String username = textOrNull(tree, FIELD_USERNAME);
        if (serverUrl == null || serverUrl.isBlank() || username == null || username.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(new Stored(serverUrl, username));
    }

    /**
     * 写入默认配置文件（服务端地址与用户名；密码不落盘）。
     *
     * @param serverUrl 服务端根地址
     * @param username  登录名
     * @throws IOException            写入失败
     * @throws IllegalArgumentException 参数为空白
     */
    public static void save(String serverUrl, String username) throws IOException {
        save(defaultConfigFile(), serverUrl, username);
    }

    /**
     * 写入指定位置的配置文件（服务端地址与用户名；密码不落盘）。写入后立即收紧文件权限。
     *
     * @param file      配置文件路径
     * @param serverUrl 服务端根地址
     * @param username  登录名
     * @throws IOException            写入失败
     * @throws IllegalArgumentException 参数为空白
     */
    public static void save(Path file, String serverUrl, String username) throws IOException {
        Objects.requireNonNull(file, "file must not be null");
        if (serverUrl == null || serverUrl.isBlank()) {
            throw new IllegalArgumentException("serverUrl 不能为空白");
        }
        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException("username 不能为空白");
        }
        ObjectNode body = MAPPER.createObjectNode();
        body.put(FIELD_SERVER_URL, serverUrl);
        body.put(FIELD_USERNAME, username);
        Path parent = file.toAbsolutePath().normalize().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(file, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(body),
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
        restrictAccess(file);
    }

    /**
     * 收紧配置文件权限：POSIX 文件系统固定 0600；Windows（ACL 视图）尽力裁剪为仅属主可读写——
     * ACL 收紧失败不阻断保存（配置内容不含凭据），由调用方知晓即可。
     */
    private static void restrictAccess(Path file) throws IOException {
        FileSystem fs = file.getFileSystem();
        Set<String> views = fs.supportedFileAttributeViews();
        if (views.contains("posix")) {
            Files.setPosixFilePermissions(file, OWNER_READ_WRITE);
            return;
        }
        if (views.contains("acl")) {
            applyOwnerOnlyAcl(file);
        }
    }

    /**
     * Windows ACL 尽力而为：把 DACL 收敛为「属主 + 当前用户允许读写」两条 ACE。收紧后立即
     * 验证当前进程仍可读写，否则回滚原 ACL——Windows 的属主可能是管理员组（UAC 上下文），
     * 只保留属主 ACE 会把当前用户锁在门外。任何失败都不阻断保存（配置内容不含凭据）。
     */
    private static void applyOwnerOnlyAcl(Path file) throws IOException {
        AclFileAttributeView view = Files.getFileAttributeView(file, AclFileAttributeView.class);
        if (view == null) {
            return;
        }
        List<AclEntry> original;
        List<AclEntry> tightened;
        try {
            original = view.getAcl();
            tightened = buildTightenedAcl(file, view);
        } catch (IOException | SecurityException | UnsupportedOperationException ignored) {
            // ACL 读取/构造失败（域账户、权限模型差异）：按「尽力而为」保持默认 ACL
            return;
        }
        if (tightened.isEmpty()) {
            return;
        }
        try {
            view.setAcl(tightened);
        } catch (IOException | SecurityException | UnsupportedOperationException ignored) {
            return;
        }
        if (!accessibleByCurrentProcess(file)) {
            // 收紧把当前进程锁在门外（典型：属主是管理员组而进程令牌是筛选后的用户）：回滚
            try {
                view.setAcl(original);
            } catch (IOException | SecurityException ignored) {
                // 回滚失败只能保留现状；配置内容不含凭据，不放大为保存失败
            }
        }
    }

    /** 收紧后的 DACL：属主允许读写 + 当前用户允许读写（属主与当前用户相同时只保留一条）。 */
    private static List<AclEntry> buildTightenedAcl(Path file, AclFileAttributeView view) throws IOException {
        List<AclEntry> entries = new ArrayList<>();
        UserPrincipal owner = view.getOwner();
        entries.add(allowReadWrite(owner));
        UserPrincipal currentUser = file.getFileSystem().getUserPrincipalLookupService()
                .lookupPrincipalByName(System.getProperty("user.name"));
        if (currentUser != null && !currentUser.getName().equals(owner.getName())) {
            entries.add(allowReadWrite(currentUser));
        }
        return entries;
    }

    private static AclEntry allowReadWrite(UserPrincipal principal) {
        return AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(principal)
                .setPermissions(ALLOWED_PERMISSIONS)
                .build();
    }

    /** 当前进程是否仍能读写该文件（用于收紧后的自检）。 */
    private static boolean accessibleByCurrentProcess(Path file) {
        try (var ignored = Files.newByteChannel(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static String textOrNull(JsonNode tree, String field) {
        JsonNode value = tree.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    /**
     * 已保存的配置（不含密码——密码永不落盘）。
     *
     * @param serverUrl 服务端根地址
     * @param username  登录名
     */
    public record Stored(String serverUrl, String username) {
    }
}
