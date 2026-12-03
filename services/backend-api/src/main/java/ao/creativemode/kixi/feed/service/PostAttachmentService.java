package ao.creativemode.kixi.feed.service;

import ao.creativemode.kixi.feed.dto.attachment.AttachmentView;
import ao.creativemode.kixi.feed.model.Post;
import ao.creativemode.kixi.feed.model.PostAttachment;
import ao.creativemode.kixi.feed.repository.PostAttachmentRepository;
import ao.creativemode.kixi.feed.repository.PostRepository;
import ao.creativemode.kixi.shared.exception.ApiException;
import ao.creativemode.kixi.shared.service.BlockedAccountReader;
import ao.creativemode.kixi.shared.service.FeedScopeAuthorizer;
import ao.creativemode.kixi.shared.storage.ImageStorage;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Files and links on a post (kixi#678).
 *
 * <p>A file is uploaded first and belongs to nobody but its uploader until a post claims it; the bytes live in
 * the same {@link ImageStorage} as the other uploads, under {@code feed-attachments/} (not under
 * {@code images/}, so no public route serves them) and are only handed out by {@link #open}, which asks the
 * post's own visibility rules: the school scope or a post shared with all of Kixi, never a hidden or deleted
 * post, never across a block.</p>
 */
@Service
public class PostAttachmentService {

    private static final Logger log = LoggerFactory.getLogger(PostAttachmentService.class);
    private static final Duration ABANDONED_AFTER = Duration.ofHours(24);
    private static final int CLEANUP_BATCH = 100;

    private final PostAttachmentRepository repository;
    private final PostRepository postRepository;
    private final FeedScopeAuthorizer scopeAuthorizer;
    private final BlockedAccountReader blockedAccounts;
    private final ImageStorage storage;
    private final Clock clock;

    public PostAttachmentService(PostAttachmentRepository repository, PostRepository postRepository,
                                 FeedScopeAuthorizer scopeAuthorizer, BlockedAccountReader blockedAccounts,
                                 ImageStorage storage, Clock clock) {
        this.repository = repository;
        this.postRepository = postRepository;
        this.scopeAuthorizer = scopeAuthorizer;
        this.blockedAccounts = blockedAccounts;
        this.storage = storage;
        this.clock = clock;
    }

    /** What a download needs: the row and its bytes. */
    public record Download(PostAttachment attachment, byte[] bytes) { }

    // ---- upload ---------------------------------------------------------------------------------

    /** Detects the bytes, stores them and answers the new, still unattached, attachment. */
    public Mono<AttachmentView> upload(Long accountId, String declaredName, byte[] bytes) {
        return Mono.fromCallable(() -> AttachmentSniffer.detect(bytes, declaredName))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(detected -> {
                    if (bytes.length > AttachmentRules.maxBytes(detected.kind())) {
                        return Mono.error(new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "Payload Too Large",
                                "The file is larger than " + (AttachmentRules.maxBytes(detected.kind()) >> 20) + " MB",
                                "ATTACHMENT_TOO_LARGE"));
                    }
                    return repository.countByUploaderAccountIdAndPostIdIsNull(accountId).flatMap(pending -> {
                        if (pending >= AttachmentRules.MAX_PENDING_PER_ACCOUNT) {
                            return Mono.<AttachmentView>error(new ApiException(HttpStatus.TOO_MANY_REQUESTS,
                                    "Too Many Requests", "Publish or remove the files you already sent before sending more",
                                    "ATTACHMENT_PENDING_LIMIT"));
                        }
                        String key = "feed-attachments/" + UUID.randomUUID() + "." + detected.extension();
                        PostAttachment row = PostAttachment.builder()
                                .uploaderAccountId(accountId)
                                .kind(detected.kind())
                                .storageKey(key)
                                .fileName(AttachmentRules.sanitizeName(declaredName, detected.extension()))
                                .mimeType(detected.mimeType())
                                .sizeBytes((long) bytes.length)
                                .position(0)
                                .createdAt(LocalDateTime.now(clock))
                                .build();
                        return storage.put(key, MediaType.parseMediaType(detected.mimeType()), bytes)
                                .then(Mono.defer(() -> repository.save(row)))
                                .onErrorResume(error -> storage.delete(key).onErrorResume(e -> Mono.empty())
                                        .then(Mono.error(error)))
                                .map(AttachmentView::of);
                    });
                });
    }

    /** Takes back an upload that has not become part of a post: only its uploader, only while unattached. */
    public Mono<Void> discard(Long accountId, Long attachmentId) {
        return repository.findById(attachmentId)
                .filter(a -> a.getUploaderAccountId().equals(accountId) && !PostAttachment.LINK.equals(a.getKind()))
                .switchIfEmpty(Mono.error(ApiException.notFound("Attachment not found")))
                .flatMap(a -> a.getPostId() != null
                        ? Mono.<Void>error(ApiException.conflict("This file is already part of a post"))
                        : repository.delete(a).then(storage.delete(a.getStorageKey()).onErrorResume(e -> Mono.empty())));
    }

    // ---- reading --------------------------------------------------------------------------------

    /**
     * The file, if the caller may see it. Every refusal is the same 404, so an id from another school, a hidden
     * post, a blocked author or a file that is not there cannot be told apart.
     */
    public Mono<Download> open(Long accountId, Long attachmentId) {
        return repository.findById(attachmentId)
                .filter(a -> !PostAttachment.LINK.equals(a.getKind()) && a.getStorageKey() != null)
                .flatMap(a -> mayRead(accountId, a)
                        .filter(allowed -> allowed)
                        .flatMap(ok -> storage.get(a.getStorageKey()).map(bytes -> new Download(a, bytes))))
                .switchIfEmpty(Mono.error(ApiException.notFound("Attachment not found")));
    }

    private Mono<Boolean> mayRead(Long accountId, PostAttachment a) {
        if (a.getPostId() == null) {
            return Mono.just(a.getUploaderAccountId().equals(accountId));
        }
        return postRepository.findByIdAndIsHiddenFalseAndDeletedAtIsNull(a.getPostId())
                .flatMap(post -> visibleTo(post, accountId))
                .defaultIfEmpty(false);
    }

    private Mono<Boolean> visibleTo(Post post, Long accountId) {
        Mono<Boolean> inReach = Boolean.TRUE.equals(post.getSharedPublicly())
                ? Mono.just(true)
                : scopeAuthorizer.scopeOf(accountId).map(scope -> scope.covers(
                        post.getInstitutionId(), post.getClassId(), post.getCourseId(), post.getSchoolYearId()))
                        .defaultIfEmpty(false);
        return inReach.flatMap(reach -> {
            if (!reach || post.getAuthorAccountId() == null || post.getAuthorAccountId().equals(accountId)) {
                return Mono.just(reach);
            }
            return blockedAccounts.blockedBetween(accountId, post.getAuthorAccountId()).map(blocked -> !blocked);
        });
    }

    /** The attachments of several posts, in order, for the feed to attach to each. */
    public Mono<Map<Long, List<AttachmentView>>> attachmentsOf(List<Long> postIds) {
        if (postIds.isEmpty()) {
            return Mono.just(Map.of());
        }
        return repository.findByPostIdInOrderByPostIdAscPositionAscIdAsc(postIds)
                .collect(Collectors.groupingBy(PostAttachment::getPostId, LinkedHashMap::new,
                        Collectors.mapping(AttachmentView::of, Collectors.toList())));
    }

    // ---- publishing -----------------------------------------------------------------------------

    /** What a post asked to attach, checked before anything is written. */
    public record Prepared(List<PostAttachment> files, List<AttachmentRules.Link> links) {
        public static final Prepared NONE = new Prepared(List.of(), List.of());

        public boolean isEmpty() {
            return files.isEmpty() && links.isEmpty();
        }
    }

    /** Pure checks on the request: link rules and the number of each kind (files are looked up by {@link #prepare}). */
    public static List<AttachmentRules.Link> checkLinks(List<String> rawLinks) {
        if (rawLinks == null || rawLinks.isEmpty()) {
            return List.of();
        }
        if (rawLinks.size() > AttachmentRules.MAX_LINKS) {
            throw ApiException.badRequest("A post has at most " + AttachmentRules.MAX_LINKS + " links");
        }
        LinkedHashSet<AttachmentRules.Link> unique = new LinkedHashSet<>();
        rawLinks.forEach(raw -> unique.add(AttachmentRules.link(raw)));
        return List.copyOf(unique);
    }

    /** Loads the uploads the caller names and refuses the ones that are not theirs, are taken, or are too many. */
    public Mono<Prepared> prepare(Long accountId, List<Long> attachmentIds, List<String> rawLinks) {
        final List<AttachmentRules.Link> links;
        try {
            links = checkLinks(rawLinks);
        } catch (ApiException invalid) {
            return Mono.error(invalid);
        }
        List<Long> ids = attachmentIds == null ? List.of() : attachmentIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (ids.size() + links.size() > AttachmentRules.MAX_PER_POST) {
            return Mono.error(ApiException.badRequest("A post has at most " + AttachmentRules.MAX_PER_POST + " attachments"));
        }
        if (ids.isEmpty()) {
            return Mono.just(new Prepared(List.of(), links));
        }
        return repository.findAllById(ids).collectMap(PostAttachment::getId).flatMap(found -> {
            List<PostAttachment> ordered = new ArrayList<>();
            for (Long id : ids) {
                PostAttachment a = found.get(id);
                if (a == null || !a.getUploaderAccountId().equals(accountId) || a.getPostId() != null
                        || PostAttachment.LINK.equals(a.getKind())) {
                    return Mono.<Prepared>error(ApiException.notFound("An attachment was not found. Send the file again."));
                }
                ordered.add(a);
            }
            try {
                List<PostAttachment> all = new ArrayList<>(ordered);
                links.forEach(l -> all.add(PostAttachment.builder().kind(PostAttachment.LINK).build()));
                AttachmentRules.requireCounts(all);
            } catch (ApiException tooMany) {
                return Mono.<Prepared>error(tooMany);
            }
            return Mono.just(new Prepared(ordered, links));
        });
    }

    /** Makes the prepared files and links part of the new post; a file taken meanwhile fails the whole publish. */
    public Mono<List<AttachmentView>> attach(Long accountId, Long postId, Prepared prepared) {
        if (prepared.isEmpty()) {
            return Mono.just(List.of());
        }
        List<PostAttachment> done = new ArrayList<>();
        return Flux.fromIterable(prepared.files())
                .index()
                .concatMap(entry -> repository.claim(entry.getT2().getId(), accountId, postId, entry.getT1().intValue())
                        .flatMap(moved -> moved > 0
                                ? Mono.fromRunnable(() -> {
                                    PostAttachment a = entry.getT2();
                                    a.setPostId(postId);
                                    a.setPosition(entry.getT1().intValue());
                                    done.add(a);
                                })
                                : Mono.error(ApiException.conflict("An attachment was already used. Send the file again."))))
                .thenMany(Flux.fromIterable(prepared.links()).index().concatMap(entry -> {
                    PostAttachment link = PostAttachment.builder()
                            .postId(postId)
                            .uploaderAccountId(accountId)
                            .kind(PostAttachment.LINK)
                            .linkUrl(entry.getT2().url())
                            .linkDomain(entry.getT2().domain())
                            .position(prepared.files().size() + entry.getT1().intValue())
                            .createdAt(LocalDateTime.now(clock))
                            .build();
                    return repository.save(link).doOnNext(done::add);
                }))
                .then(Mono.fromSupplier(() -> done.stream().map(AttachmentView::of).toList()));
    }

    // ---- housekeeping ---------------------------------------------------------------------------

    /** Deletes the uploads nobody attached within a day, with their bytes. */
    public Mono<Long> cleanupAbandoned() {
        return repository.findAbandoned(LocalDateTime.now(clock).minus(ABANDONED_AFTER), CLEANUP_BATCH)
                .concatMap(a -> storage.delete(a.getStorageKey()).onErrorResume(e -> Mono.empty())
                        .then(repository.delete(a)).thenReturn(1L))
                .count();
    }

    @Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT10M")
    void scheduledCleanup() {
        cleanupAbandoned().subscribe(
                removed -> { if (removed > 0) log.info("Removed {} abandoned post uploads", removed); },
                error -> log.warn("Post upload cleanup failed", error));
    }
}
