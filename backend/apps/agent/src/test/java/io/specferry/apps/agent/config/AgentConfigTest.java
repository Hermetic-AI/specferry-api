package io.specferry.apps.agent.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link AgentConfig} 读写测试：配置只含 serverUrl/username（密码永不落盘）、
 * 缺失返回空、损坏报错、POSIX 下权限 0600（Windows 断言跳过）。
 */
class AgentConfigTest {

    @TempDir
    Path tempDir;

    private static final String SERVER_URL = "http://127.0.0.1:8080";
    private static final String USERNAME = "alice";

    @Test
    void saveThenLoadRoundTrips() throws IOException {
        Path file = tempDir.resolve("agent.json");
        AgentConfig.save(file, SERVER_URL, USERNAME);
        Optional<AgentConfig.Stored> stored = AgentConfig.load(file);
        assertThat(stored).isPresent();
        assertThat(stored.get().serverUrl()).isEqualTo(SERVER_URL);
        assertThat(stored.get().username()).isEqualTo(USERNAME);
    }

    @Test
    void savedFileCarriesOnlyServerUrlAndUsername() throws IOException {
        Path file = tempDir.resolve("agent.json");
        AgentConfig.save(file, SERVER_URL, USERNAME);
        String content = Files.readString(file);
        assertThat(content).contains("\"serverUrl\"").contains("\"username\"");
        // 密码永不落盘：任何形式的密码字段都不允许出现
        assertThat(content.toLowerCase()).doesNotContain("password");
    }

    @Test
    void loadMissingFileIsEmpty() {
        assertThat(AgentConfig.load(tempDir.resolve("absent.json"))).isEmpty();
    }

    @Test
    void loadIncompleteFileIsEmpty() throws IOException {
        Path file = tempDir.resolve("agent.json");
        Files.writeString(file, "{\"serverUrl\":\"http://x\"}");
        assertThat(AgentConfig.load(file)).isEmpty();
    }

    @Test
    void loadMalformedFileThrows() throws IOException {
        Path file = tempDir.resolve("broken.json");
        Files.writeString(file, "{\"serverUrl\": ");
        assertThatThrownBy(() -> AgentConfig.load(file)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void saveRejectsBlankServerUrl() {
        Path file = tempDir.resolve("agent.json");
        assertThatThrownBy(() -> AgentConfig.save(file, " ", USERNAME))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void saveRejectsBlankUsername() {
        Path file = tempDir.resolve("agent.json");
        assertThatThrownBy(() -> AgentConfig.save(file, SERVER_URL, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void defaultConfigFileSitsUnderUserHomeDotSpecferry() {
        Path expected = Path.of(System.getProperty("user.home"), ".specferry", "agent.json");
        assertThat(AgentConfig.defaultConfigFile()).isEqualTo(expected);
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void posixPermissionsAreOwnerReadWriteOnly() throws IOException {
        Path file = tempDir.resolve("agent.json");
        AgentConfig.save(file, SERVER_URL, USERNAME);
        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(file);
        assertThat(permissions).isEqualTo(PosixFilePermissions.fromString("rw-------"));
    }
}
