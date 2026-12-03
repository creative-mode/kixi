package ao.creativemode.kixi.feed.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;

import java.time.LocalDateTime;

/**
 * A file or a link on a post (kixi#678). A file row is created by the upload, with no post yet
 * ({@code postId} null: only its uploader reads it); a link row is created together with the post.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Table("post_attachments")
public class PostAttachment {

    public static final String IMAGE = "IMAGE";
    public static final String VIDEO = "VIDEO";
    public static final String FILE = "FILE";
    public static final String LINK = "LINK";

    @Id
    private Long id;

    @Column("post_id")
    private Long postId;

    @Column("uploader_account_id")
    private Long uploaderAccountId;

    @Column("kind")
    private String kind;

    /** Where the bytes are in the storage; never sent to a client. Null for a link. */
    @Column("storage_key")
    private String storageKey;

    /** The sanitised name shown to the reader and offered on download. */
    @Column("file_name")
    private String fileName;

    /** The type the server detected from the bytes, not the one the client declared. */
    @Column("mime_type")
    private String mimeType;

    @Column("size_bytes")
    private Long sizeBytes;

    @Column("link_url")
    private String linkUrl;

    @Column("link_domain")
    private String linkDomain;

    @Column("position")
    private Integer position;

    @Column("created_at")
    private LocalDateTime createdAt;
}
