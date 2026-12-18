package io.specferry.apps.server.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.ArrayList;
import java.util.List;

/** 公开快照白名单，与内部对象、调试请求及环境配置隔离。 */
public record DocShareSnapshot(
        @NotBlank @Size(max = 200) String title,
        @NotNull @Size(min = 1, max = 1000) List<@NotNull @Valid Document> documents) {

    public static final int MAX_DESCRIPTION = 524288;

    public record Document(
            @JsonProperty(required = true) @NotBlank @Size(max = 256) String name,
            @NotNull @Pattern(regexp = "GET|POST|PUT|PATCH|DELETE|HEAD|OPTIONS|SSE|WS|MCP|A2A|SIO|WEBHOOK|TCP|GRPC|DUBBO")
            String method,
            @NotNull @Size(max = 2048) @Pattern(regexp = "/(?!/)[^?#\\\\\\p{Cntrl}]*") String path,
            @NotNull @Size(max = MAX_DESCRIPTION) String description,
            @NotNull @Size(max = 32) List<@NotNull @Valid Section> sections) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Section(
            @JsonProperty(required = true) @NotBlank @Size(max = 256) String title,
            @Size(max = 16384) String description,
            @NotNull @Size(max = 2000) List<@NotNull @Valid Field> fields) {

        private static final java.util.regex.Pattern SENSITIVE = java.util.regex.Pattern.compile(
                "(?i)authorization|cookie|password|passwd|token|secret|signature|credential|api[-_ ]?key"
                        + "|private[-_ ]?key|session[-_ ]?id|密钥|密码|令牌|口令");
        private static final java.util.regex.Pattern HEADERS = java.util.regex.Pattern.compile("(?i)header|cookie|请求头");
        private static final java.util.regex.Pattern CREDENTIAL = java.util.regex.Pattern.compile(
                "(?i)^\\s*(?:Bearer\\s|Basic\\s|eyJ|sk-|ghp_)|\\{\\{|<script");

        public Section {
            if (fields != null && fields.size() <= 2000) {
                fields = filterExamples(title, fields);
            }
        }

        // 即使客户端遗漏脱敏，也不保存请求头、凭据字段及其子字段的示例。
        private static List<Field> filterExamples(String title, List<Field> fields) {
            boolean headers = title != null && HEADERS.matcher(title).find();
            List<Field> clean = new ArrayList<>(fields.size());
            int hiddenDepth = Integer.MAX_VALUE;
            for (Field field : fields) {
                if (field != null && field.depth() != null && field.name() != null) {
                    if (field.depth() <= hiddenDepth) {
                        hiddenDepth = SENSITIVE.matcher(field.name()).find() ? field.depth() : Integer.MAX_VALUE;
                    }
                    if (field.example() != null && (headers || hiddenDepth != Integer.MAX_VALUE
                            || CREDENTIAL.matcher(field.example()).find())) {
                        field = new Field(field.name(), field.type(), field.depth(), field.required(),
                                field.description(), null);
                    }
                }
                clean.add(field);
            }
            return clean;
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Field(
            @JsonProperty(required = true) @NotBlank @Size(max = 256) String name,
            @NotNull @Size(max = 128) String type,
            @NotNull @Min(0) @Max(64) Integer depth,
            @NotNull Boolean required,
            @NotNull @Size(max = 16384) String description,
            @Size(max = 4096) String example) {
    }
}
