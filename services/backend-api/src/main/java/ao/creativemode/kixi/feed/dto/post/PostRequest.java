package ao.creativemode.kixi.feed.dto.post;

import ao.creativemode.kixi.feed.enums.PostType;
import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;

/**
 * {@code classId} is the only scope the client names; the school, the course
 * and the school year are derived from it on the server (issue #120, point 4
 * of the review: a client-supplied scope cannot be trusted).
 */
public record PostRequest(
        @NotNull(message = "Post type is required")
        PostType type,

        @NotNull(message = "classId is required")
        Long classId,

        String title,

        /** Required for a DOUBT or TOPIC; a SIMULATION card may go without a note. */
        String content,

        /** Only for a SIMULATION post: the finished attempt to publish. The figures come from the server. */
        Long simulationId,

        /** A built post (issue #347): optional on a DOUBT or TOPIC, required on a STUDY_CARD, SOLUTION or CHALLENGE. */
        java.util.List<PostBlock> blocks,

        /** Only for a SIMULATION post: whether the class sees the score. Absent or true keeps the old behaviour; false hides the figures from everyone but the author (kixi#612). */
        Boolean showScore,

        /**
         * Share the post with all of Kixi, so it can be recommended outside the author's school (kixi#674).
         * Absent or false keeps it inside the school, as every post was before.
         */
        Boolean sharePublicly,

        /**
         * Files already uploaded to {@code POST /api/v1/feed/attachments} by the author, to show on the post
         * (kixi#678): in the order given, at most 10 attachments in all. An id that is not the author's or
         * was already used is a 404.
         */
        java.util.List<Long> attachmentIds,

        /** Links to show on the post (kixi#678): http or https only, at most 5. They are stored, never fetched. */
        java.util.List<String> links
) {

    /** The request as it was before attachments existed. */
    public PostRequest(PostType type, Long classId, String title, String content, Long simulationId, java.util.List<PostBlock> blocks, Boolean showScore, Boolean sharePublicly) {
        this(type, classId, title, content, simulationId, blocks, showScore, sharePublicly, null, null);
    }

    /** The request as it was before sharePublicly existed. */
    public PostRequest(PostType type, Long classId, String title, String content, Long simulationId, java.util.List<PostBlock> blocks, Boolean showScore) {
        this(type, classId, title, content, simulationId, blocks, showScore, null, null, null);
    }

    /** The request as it was before the blocks existed. */
    public PostRequest(PostType type, Long classId, String title, String content, Long simulationId) {
        this(type, classId, title, content, simulationId, null, null, null, null, null);
    }

    /** The request as it was before showScore existed. */
    public PostRequest(PostType type, Long classId, String title, String content, Long simulationId, java.util.List<PostBlock> blocks) {
        this(type, classId, title, content, simulationId, blocks, null, null, null, null);
    }

    private static final int MAX_CONTENT = 2000;
    private static final int MIN_TEXT_CONTENT = 5;

    /**
     * A text post needs 5 to 2000 characters; a SIMULATION card's note is optional but
     * still capped. Checked here, on the DTO, so a bad body is a 400 before the service.
     */
    @JsonIgnore
    @AssertTrue(message = "Content must have 5 to 2000 characters (optional for SIMULATION posts)")
    public boolean isContentValid() {
        if (type == null) {
            return true; // reported by @NotNull on type
        }
        if (blocks != null && !blocks.isEmpty()) {
            return content == null || content.trim().length() <= MAX_CONTENT; // the summary comes from the blocks
        }
        int length = content == null ? 0 : content.trim().length();
        if (length > MAX_CONTENT) {
            return false;
        }
        return type == PostType.SIMULATION || length >= MIN_TEXT_CONTENT;
    }
}
