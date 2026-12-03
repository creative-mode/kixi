package ao.creativemode.kixi.feed.dto.attachment;

import ao.creativemode.kixi.feed.model.PostAttachment;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * An attachment as a client sees it (kixi#678). The storage key never leaves the server; a file is read
 * from {@code GET /api/v1/feed/attachments/{id}/file}, a link carries its own address.
 *
 * @param kind      {@code IMAGE}, {@code VIDEO}, {@code FILE} or {@code LINK}
 * @param name      the sanitised file name (files only)
 * @param mimeType  the type detected from the bytes (files only)
 * @param sizeBytes the size (files only)
 * @param linkUrl   the http(s) address (links only)
 * @param domain    the site name to show, without {@code www.} (links only)
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AttachmentView(
        Long id,
        String kind,
        String name,
        String mimeType,
        Long sizeBytes,
        String linkUrl,
        String domain
) {
    public static AttachmentView of(PostAttachment a) {
        return new AttachmentView(a.getId(), a.getKind(), a.getFileName(), a.getMimeType(), a.getSizeBytes(),
                a.getLinkUrl(), a.getLinkDomain());
    }
}
