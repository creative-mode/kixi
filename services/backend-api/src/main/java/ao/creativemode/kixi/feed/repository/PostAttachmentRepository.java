package ao.creativemode.kixi.feed.repository;

import ao.creativemode.kixi.feed.model.PostAttachment;
import org.springframework.data.r2dbc.repository.Modifying;
import org.springframework.data.r2dbc.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.data.repository.reactive.ReactiveCrudRepository;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.Collection;

@Repository
public interface PostAttachmentRepository extends ReactiveCrudRepository<PostAttachment, Long> {

    Flux<PostAttachment> findByPostIdInOrderByPostIdAscPositionAscIdAsc(Collection<Long> postIds);

    Flux<PostAttachment> findByPostIdOrderByPositionAscIdAsc(Long postId);

    Mono<Long> countByUploaderAccountIdAndPostIdIsNull(Long uploaderAccountId);

    /**
     * Takes an upload for a post, once: the row must be the caller's, still unattached and a file
     * (a link is never claimed). Answers how many rows moved, so a stolen or reused id counts 0.
     */
    @Modifying
    @Query("""
            UPDATE post_attachments SET post_id = :postId, position = :position
            WHERE id = :id AND uploader_account_id = :accountId AND post_id IS NULL AND kind <> 'LINK'
            """)
    Mono<Integer> claim(@Param("id") Long id, @Param("accountId") Long accountId,
                        @Param("postId") Long postId, @Param("position") int position);

    @Query("""
            SELECT * FROM post_attachments
            WHERE post_id IS NULL AND created_at < :before
            ORDER BY id LIMIT :batch
            """)
    Flux<PostAttachment> findAbandoned(@Param("before") LocalDateTime before, @Param("batch") int batch);
}
