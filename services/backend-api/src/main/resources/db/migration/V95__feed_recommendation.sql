-- Feed recomendado («Para ti», kixi#674).
--
-- O feed da escola é isolado por instituição (#120). Para um aluno sem escola, ou para
-- descobrir conteúdo de fora, só se recomendam publicações que o AUTOR escolheu partilhar com
-- todo o Kixi: `shared_publicly`, desligado por omissão e só ligado na criação.
ALTER TABLE posts ADD COLUMN IF NOT EXISTS shared_publicly BOOLEAN NOT NULL DEFAULT FALSE;

-- O candidato público mais recente primeiro, sem varrer as publicações privadas das escolas.
CREATE INDEX IF NOT EXISTS idx_posts_shared_publicly_recent
    ON posts (created_at DESC, id DESC)
    WHERE shared_publicly AND deleted_at IS NULL AND is_hidden = FALSE;

-- Sinais do utilizador (o que aplaudiu, o que comentou, o que tentou): leituras por conta e data.
CREATE INDEX IF NOT EXISTS idx_post_reactions_account_recent
    ON post_reactions (account_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_post_comments_author_recent
    ON post_comments (author_account_id, created_at DESC)
    WHERE deleted_at IS NULL;

-- Popularidade de um enunciado: tentativas recentes agrupadas por enunciado.
CREATE INDEX IF NOT EXISTS idx_simulations_recent_by_statement
    ON simulations (started_at DESC, statement_id)
    WHERE deleted_at IS NULL;
