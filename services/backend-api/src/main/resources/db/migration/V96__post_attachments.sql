-- Anexos de uma publicação (kixi#678): imagens, vídeos, ficheiros e links.
--
-- Um ficheiro é enviado ANTES de a publicação existir (para haver progresso e remoção no compositor):
-- nasce com `post_id` nulo, só o seu autor o vê, e passa a ser da publicação quando esta é criada.
-- O que nunca chega a ser anexado é apagado por uma limpeza periódica. Um link não tem ficheiro:
-- guarda só o endereço (http/https) e o domínio, e é sempre criado junto com a publicação.
CREATE TABLE IF NOT EXISTS post_attachments (
    id BIGSERIAL PRIMARY KEY,
    post_id BIGINT NULL REFERENCES posts(id) ON DELETE CASCADE,
    uploader_account_id BIGINT NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    kind VARCHAR(10) NOT NULL,
    storage_key VARCHAR(200) NULL,
    file_name VARCHAR(120) NULL,
    mime_type VARCHAR(100) NULL,
    size_bytes BIGINT NULL,
    link_url VARCHAR(500) NULL,
    link_domain VARCHAR(255) NULL,
    position INTEGER NOT NULL DEFAULT 0,
    created_at TIMESTAMP WITHOUT TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT chk_post_attachments_kind CHECK (kind IN ('IMAGE', 'VIDEO', 'FILE', 'LINK')),
    CONSTRAINT chk_post_attachments_shape CHECK (
        (kind = 'LINK' AND link_url IS NOT NULL AND storage_key IS NULL)
        OR (kind <> 'LINK' AND storage_key IS NOT NULL AND link_url IS NULL))
);

-- Os anexos de várias publicações de uma vez (o feed lê uma página inteira).
CREATE INDEX IF NOT EXISTS idx_post_attachments_post ON post_attachments (post_id, position, id);

-- Os envios ainda por anexar de uma conta (limite por conta) e a limpeza dos esquecidos.
CREATE INDEX IF NOT EXISTS idx_post_attachments_pending
    ON post_attachments (uploader_account_id, created_at)
    WHERE post_id IS NULL;
