package ao.creativemode.kixi.feed.enums;

import lombok.AllArgsConstructor;
import lombok.Getter;

@AllArgsConstructor
@Getter
public enum PostType {
    EXAM("exam"),
    MILESTONE("milestone"),
    DOUBT("doubt"),
    TOPIC("topic"),
    SIMULATION("simulation"),
    STUDY_CARD("study_card"),
    SOLUTION("solution"),
    CHALLENGE("challenge"),
    /** A simple share of another post (kixi#700): no text of its own, the original goes embedded. */
    SHARE("share"),
    /** A share with the sharer's own comment (kixi#700). */
    QUOTE("quote");

    private final String value;

    /** Types a student or teacher may create by hand; EXAM and MILESTONE are system-generated. SIMULATION is the result card of an exam the author finished. */
    public boolean isManual() {
        return this == DOUBT || this == TOPIC || this == SIMULATION || usesBlocks();
    }

    /** Types that only make sense as a built post (issue #347): they need blocks. */
    public boolean usesBlocks() {
        return this == STUDY_CARD || this == SOLUTION || this == CHALLENGE;
    }

    /** SHARE and QUOTE are made only by {@code POST /posts/{id}/shares}, never through the generic create. */
    public boolean isShare() {
        return this == SHARE || this == QUOTE;
    }

    public static PostType fromValue(String value) {
        for (PostType type : values()) {
            if (type.value.equalsIgnoreCase(value)) {
                return type;
            }
        }
        throw new IllegalArgumentException("Invalid post type: " + value);
    }
}
