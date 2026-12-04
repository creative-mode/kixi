-- Respostas aninhadas aos comentários (kixi#respostas).
--
-- `parent_comment_id` liga uma resposta ao comentário de topo do fio (profundidade máxima 2: comentário -> resposta;
-- responder a uma resposta liga à raiz do fio, quem aplica a regra é o serviço). `reply_to_account_id` guarda o autor do
-- comentário a que se respondeu de facto (pode ser a raiz ou outra resposta), para as notificações «respondeu ao teu comentário».
-- ON DELETE CASCADE: o apagamento é lógico (deleted_at), o cascade só vale se a linha for removida à mão.
ALTER TABLE post_comments
    ADD COLUMN IF NOT EXISTS parent_comment_id BIGINT NULL REFERENCES post_comments(id) ON DELETE CASCADE,
    ADD COLUMN IF NOT EXISTS reply_to_account_id BIGINT NULL REFERENCES accounts(id) ON DELETE SET NULL;

-- Listagem de topo (parent IS NULL) e de respostas de um comentário, sempre por ordem cronológica.
CREATE INDEX IF NOT EXISTS idx_post_comments_post_parent_created
    ON post_comments (post_id, parent_comment_id, created_at);
