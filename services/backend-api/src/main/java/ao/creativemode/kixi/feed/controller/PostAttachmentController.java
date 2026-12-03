package ao.creativemode.kixi.feed.controller;

import ao.creativemode.kixi.feed.dto.attachment.AttachmentView;
import ao.creativemode.kixi.feed.model.PostAttachment;
import ao.creativemode.kixi.feed.service.AttachmentRules;
import ao.creativemode.kixi.feed.service.PostAttachmentService;
import ao.creativemode.kixi.shared.exception.ApiException;
import ao.creativemode.kixi.shared.service.ApiAbuseRateLimiter;
import ao.creativemode.kixi.shared.service.CurrentAccountService;
import java.time.Duration;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * Files on a post (kixi#678). The upload comes first and answers an id that the post then names in
 * {@code attachmentIds}; the file is delivered only through {@link #file}, which asks who the caller is.
 *
 * <p>What the bytes are is decided from the bytes ({@code AttachmentSniffer}), the type served is the detected
 * one, every response carries {@code nosniff} and a {@code sandbox} policy, and only an image or a video is
 * shown inline: any other file is a download. The upload shares the per-account upload limit with the other
 * upload routes.</p>
 */
@RestController
@RequestMapping("/api/v1/feed/attachments")
public class PostAttachmentController {

    private final PostAttachmentService service;
    private final CurrentAccountService current;
    private final ApiAbuseRateLimiter abuseRateLimiter;

    public PostAttachmentController(PostAttachmentService service, CurrentAccountService current,
                                    ApiAbuseRateLimiter abuseRateLimiter) {
        this.service = service;
        this.current = current;
        this.abuseRateLimiter = abuseRateLimiter;
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public Mono<AttachmentView> upload(@RequestPart("file") FilePart file) {
        return current.requiredAccountId()
                .flatMap(accountId -> abuseRateLimiter.checkUpload(accountId)
                        .then(DataBufferUtils.join(file.content(), (int) AttachmentRules.maxUploadBytes()))
                        .map(buffer -> {
                            try {
                                byte[] bytes = new byte[buffer.readableByteCount()];
                                buffer.read(bytes);
                                return bytes;
                            } finally {
                                DataBufferUtils.release(buffer);
                            }
                        })
                        .onErrorMap(DataBufferLimitException.class, e -> new ApiException(HttpStatus.PAYLOAD_TOO_LARGE,
                                "Payload Too Large", "The file is larger than " + (AttachmentRules.maxUploadBytes() >> 20) + " MB",
                                "ATTACHMENT_TOO_LARGE"))
                        .switchIfEmpty(Mono.error(ApiException.badRequest("The file is empty")))
                        .flatMap(bytes -> service.upload(accountId, file.filename(), bytes)));
    }

    /** Takes back a file that was uploaded and not yet published. */
    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public Mono<Void> discard(@PathVariable Long id) {
        return current.requiredAccountId().flatMap(accountId -> service.discard(accountId, id));
    }

    /** The bytes, for whoever may see the post it belongs to (its uploader before it is published). Supports {@code Range}. */
    @GetMapping("/{id}/file")
    public Mono<ResponseEntity<Resource>> file(@PathVariable Long id) {
        return current.requiredAccountId()
                .flatMap(accountId -> service.open(accountId, id))
                .map(download -> {
                    PostAttachment a = download.attachment();
                    boolean inline = PostAttachment.IMAGE.equals(a.getKind()) || PostAttachment.VIDEO.equals(a.getKind());
                    ContentDisposition disposition = (inline ? ContentDisposition.inline() : ContentDisposition.attachment())
                            .filename(a.getFileName(), java.nio.charset.StandardCharsets.UTF_8)
                            .build();
                    return ResponseEntity.ok()
                            .contentType(MediaType.parseMediaType(a.getMimeType()))
                            .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                            .header("X-Content-Type-Options", "nosniff")
                            .header("Content-Security-Policy", "default-src 'none'; sandbox")
                            .cacheControl(CacheControl.maxAge(Duration.ofMinutes(10)).cachePrivate())
                            .<Resource>body(new ByteArrayResource(download.bytes()));
                });
    }
}
