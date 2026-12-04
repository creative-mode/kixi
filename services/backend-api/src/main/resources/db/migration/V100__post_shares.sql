-- Partilhar publicações (kixi#700).
--
-- Uma partilha é uma linha de `posts` (tipo `share`, sem texto, ou `quote`, com o comentário de quem partilha) que aponta
-- para a publicação original em `shared_post_id`. Assim a partilha entra nas listagens, reações, comentários, denúncias e
-- moderação como qualquer publicação, e o âmbito dela é a turma de quem partilha; quem a vê tem de poder ver também o
-- original (regra aplicada nas consultas, não aqui).
ALTER TABLE posts ADD COLUMN IF NOT EXISTS shared_post_id BIGINT NULL REFERENCES posts(id);

-- Uma partilha simples por pessoa e por publicação (idempotente). As citações podem ser várias; desfazer a partilha
-- apaga-a logicamente e liberta o par para uma nova.
CREATE UNIQUE INDEX IF NOT EXISTS uq_posts_one_plain_share
    ON posts (author_account_id, shared_post_id)
    WHERE type = 'share' AND deleted_at IS NULL;

-- O contador de partilhas e a lista de «quem partilhou» lêem por original.
CREATE INDEX IF NOT EXISTS idx_posts_shared_post
    ON posts (shared_post_id, created_at DESC)
    WHERE shared_post_id IS NOT NULL AND deleted_at IS NULL;
