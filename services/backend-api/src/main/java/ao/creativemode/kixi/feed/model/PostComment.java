package ao.creativemode.kixi.feed.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;

import java.time.LocalDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Table("post_comments")
public class PostComment {

    @Id
    private Long id;

    @Column("post_id")
    private Long postId;

    @Column("author_account_id")
    private Long authorAccountId;

    @Column("content")
    private String content;

    @Column("is_hidden")
    private Boolean isHidden;

    /** A resposta que o autor da publicação aceitou (no máximo uma por publicação). */
    @Column("is_accepted")
    @Builder.Default
    private Boolean isAccepted = false;

    @CreatedDate
    @Column("created_at")
    private LocalDateTime createdAt;

    @LastModifiedDate
    @Column("updated_at")
    private LocalDateTime updatedAt;

    /** Set only when the comment is edited (kixi#593); null for a fresh row and for moderation only. */
    @Column("edited_at")
    private LocalDateTime editedAt;

    /** The top-level comment this one answers; null for a top-level comment (replies go two levels deep at most). */
    @Column("parent_comment_id")
    private Long parentCommentId;

    /** Who wrote the comment this one was actually addressed to (the root or another reply); drives «respondeu ao teu comentário». */
    @Column("reply_to_account_id")
    private Long replyToAccountId;

    @Column("deleted_at")
    private LocalDateTime deletedAt;

    public void hide() {
        this.isHidden = true;
    }

    /**
     * The counterpart of {@code hide}, so a moderator who took a comment down can
     * put it back. Unlike {@link Post#unhide()} there is nothing to clear here:
     * {@code post_comments} carries no {@code hidden_by_account_id} nor
     * {@code hidden_at} to wipe, only the flag itself.
     */
    public void unhide() {
        this.isHidden = false;
    }

    public void markAsDeleted() {
        this.deletedAt = LocalDateTime.now();
    }

    public boolean isDeleted() {
        return this.deletedAt != null;
    }
}
