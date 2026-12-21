package io.specferry.apps.server.api.dto;

import io.specferry.apps.server.api.dto.DocShareSnapshot.Document;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

/** 仅创建和管理时使用。匿名读取只返回 DocShareSnapshot。 */
public record DocShareRequest(
        @NotBlank @Size(max = 200) String title,
        @NotNull @Size(min = 1, max = 1000) List<@NotNull @Valid Document> documents,
        @Valid Source source,
        @Min(1) @Max(365) Integer validDays) {

    public record Source(
            @NotBlank String lineId,
            @NotNull @Min(1) Long rev,
            @NotNull @Size(min = 1, max = 1000) List<@NotBlank String> objectIds,
            @NotNull @Size(min = 1, max = 1000) List<@NotBlank @Size(min = 64, max = 64) String> objectDigests) {
    }

    public DocShareSnapshot publicSnapshot() {
        return new DocShareSnapshot(title, documents);
    }
}
