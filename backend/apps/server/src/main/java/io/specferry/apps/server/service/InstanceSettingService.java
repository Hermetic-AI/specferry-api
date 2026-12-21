package io.specferry.apps.server.service;

import io.specferry.apps.server.auth.AuthSchema;
import io.specferry.core.model.ObjectId;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Objects;

/**
 * 平台级设置（docs/24 §4.1 第一批，表 {@code instance_setting}，V14）。目前只有开放注册一个键。
 *
 * <p>读取顺序：数据库行优先；没有行时回落到配置 {@code specferry.auth.allow-register}
 * （默认 false）。管理员在页面上一旦切换，就以数据库为准。
 */
public class InstanceSettingService {

    /** 开放注册的设置键。 */
    public static final String KEY_ALLOW_REGISTER = "auth.allow-register";

    private final JdbcTemplate jdbcTemplate;

    private final boolean allowRegisterDefault;

    public InstanceSettingService(JdbcTemplate jdbcTemplate, boolean allowRegisterDefault) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        this.allowRegisterDefault = allowRegisterDefault;
    }

    /** 开放注册是否开启。 */
    public boolean allowRegister() {
        List<String> rows = jdbcTemplate.queryForList(
                "SELECT value FROM " + AuthSchema.TABLE_INSTANCE_SETTING + " WHERE name = ?",
                String.class, KEY_ALLOW_REGISTER);
        if (rows.isEmpty()) {
            return allowRegisterDefault;
        }
        return Boolean.parseBoolean(rows.get(0));
    }

    /** 写入开放注册；以数据库为准，之后改配置不再生效。 */
    public void setAllowRegister(boolean value, ObjectId updatedBy) {
        jdbcTemplate.update("INSERT INTO " + AuthSchema.TABLE_INSTANCE_SETTING
                        + "(name, value, updated_by, updated_at) VALUES (?, ?, ?, UTC_TIMESTAMP(6))"
                        + " ON DUPLICATE KEY UPDATE value = VALUES(value), updated_by = VALUES(updated_by),"
                        + " updated_at = VALUES(updated_at)",
                KEY_ALLOW_REGISTER, Boolean.toString(value), updatedBy == null ? null : updatedBy.toBytes());
    }
}
