package io.specferry.apps.server.api;

import io.specferry.apps.server.api.dto.DocShareSnapshot;
import io.specferry.apps.server.api.dto.DocShareRequest;
import io.specferry.apps.server.security.RequestSizeLimitFilter;
import io.specferry.apps.server.service.DocShareService;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

@RestController
public class DocShareController {

    public static final String PROJECT_SHARES = "/api/v1/projects/{projectId}/doc-shares";
    public static final String PUBLIC_SHARE = "/api/v1/public/doc-shares/{token}";
    static final int MAX_BYTES = 16 * 1024 * 1024;

    private final DocShareService shares;

    public DocShareController(DocShareService shares) {
        this.shares = shares;
    }

    @GetMapping(PROJECT_SHARES)
    public List<DocShareService.ShareSummary> list(@PathVariable String projectId, Authentication authentication,
            @RequestParam(defaultValue = "false") boolean all) {
        return shares.list(projectId, authentication.getName(), all);
    }

    @PostMapping(path = PROJECT_SHARES, consumes = MediaType.APPLICATION_JSON_VALUE)
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = DocShareRequest.class)))
    public ResponseEntity<?> create(@PathVariable String projectId, Authentication authentication,
            InputStream input) throws IOException {
        // 包括无 Content-Length 的分块请求，反序列化之前就限制读取量。
        byte[] body = input.readNBytes(MAX_BYTES + 1);
        if (body.length > MAX_BYTES) {
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                    .body(ApiError.of(RequestSizeLimitFilter.CODE_PAYLOAD_TOO_LARGE, "分享文档不能超过 16 MiB"));
        }
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
                .body(shares.create(projectId, authentication.getName(), body));
    }

    @GetMapping(path = PUBLIC_SHARE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<DocShareSnapshot> read(@PathVariable String token) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header("X-Robots-Tag", "noindex, nofollow")
                .header("Referrer-Policy", "no-referrer")
                .body(shares.read(token));
    }

    @DeleteMapping(PROJECT_SHARES + "/{id}")
    public ResponseEntity<Void> revoke(@PathVariable String projectId, @PathVariable String id,
            Authentication authentication, @RequestParam(defaultValue = "false") boolean all) {
        shares.revoke(projectId, authentication.getName(), id, all);
        return ResponseEntity.noContent().build();
    }
}
