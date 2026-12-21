package io.specferry.apps.server.auth.external;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/**
 * 启动时按 {@code code} 幂等导入部署配置里预置的登录方式（docs/25 §4.4 第二批）。{@code managed_by=FILE}
 * 的登录方式每次启动以部署配置为准（页面上只能停用/启用）；页面上同标识的 PAGE 行不覆盖（记日志跳过）。
 *
 * <p>配置非法（读不到文件、校验不通过）时跳过该条并记 ERROR 日志，不阻断启动——实例仍然可用，
 * 管理员可以在页面上补一条或修正部署配置。
 */
public class LoginProviderFileImporter implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(LoginProviderFileImporter.class);

    private final LoginProviderProperties properties;

    private final LoginProviderService providers;

    private final ObjectMapper objectMapper;

    public LoginProviderFileImporter(LoginProviderProperties properties, LoginProviderService providers,
            ObjectMapper objectMapper) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.providers = Objects.requireNonNull(providers, "providers must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    @Override
    public void run(ApplicationArguments args) {
        if (properties.providers().isEmpty()) {
            return;
        }
        log.info("发现 {} 条部署配置预置的登录方式，开始按 code 幂等导入", properties.providers().size());
        for (LoginProviderProperties.ProviderPreset preset : properties.providers()) {
            try {
                providers.importFilePreset(toFilePreset(preset));
            } catch (Exception e) {
                // 跳过而不是阻断启动：实例仍可用，管理员可在页面补配或修正部署配置
                log.error("部署配置预置的登录方式 {} 导入失败，已跳过：{}", preset.code(), e.getMessage());
            }
        }
    }

    private LoginProviderService.FilePreset toFilePreset(LoginProviderProperties.ProviderPreset preset) {
        if (preset.code() == null || preset.code().isBlank()) {
            throw new IllegalArgumentException("code 不能为空");
        }
        String configJson = resolveConfigJson(preset);
        // 校验：不合法的配置在启动日志里明确报出，不写进数据库
        providers.parseAndValidate(preset.kind(), parse(configJson));
        ProvisionConfig provision = preset.provision() == null
                ? ProvisionConfig.defaults() : preset.provision().toProvisionConfig();
        String secretEnc = null;
        if (preset.secret() != null && !preset.secret().isBlank()) {
            // 预置密钥与页面保存同一条路：经信封加密；主密钥未配置时 importFilePreset 前就给出明确错误
            secretEnc = providers.encryptForImport(preset.secret().trim());
        }
        return new LoginProviderService.FilePreset(preset.code().trim(),
                preset.kind() == null ? "" : preset.kind().trim(),
                preset.displayName() == null ? preset.code() : preset.displayName(),
                !Boolean.FALSE.equals(preset.enabled()),
                preset.sortOrder() == null ? 0 : preset.sortOrder(),
                configJson, secretEnc, providers.serializeProvision(provision));
    }

    private JsonNode parse(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException("接口配置不是合法 JSON：" + e.getMessage(), e);
        }
    }

    private String resolveConfigJson(LoginProviderProperties.ProviderPreset preset) {
        if (preset.configFile() != null && !preset.configFile().isBlank()) {
            // 文件路径读 JSON（推荐 Compose secrets 挂载），密钥类的值经环境变量注入文件内容
            try {
                return Files.readString(Path.of(preset.configFile().trim()), StandardCharsets.UTF_8);
            } catch (Exception e) {
                throw new IllegalArgumentException("接口配置文件读取失败：" + preset.configFile(), e);
            }
        }
        if (preset.configInline() != null && !preset.configInline().isEmpty()) {
            try {
                return objectMapper.writeValueAsString(preset.configInline());
            } catch (Exception e) {
                throw new IllegalArgumentException("内联接口配置序列化失败", e);
            }
        }
        throw new IllegalArgumentException("config-file 与 config-inline 至少配置一项");
    }
}
