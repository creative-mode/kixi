-- V98: avisos da escola para professores e/ou alunos (kixi#679).
--
-- Só o coordenador da instituição (ou o ADMIN) emite. O público é derivado das ligações que já existem
-- (institution_teachers, institution_students, matrículas, atribuições); nada é copiado por destinatário.
-- O «lido» é por conta; o «Marcar tudo como lido» do sino (notification_reads) também conta.
CREATE TABLE institution_notices (
    id              BIGSERIAL PRIMARY KEY,
    institution_id  BIGINT NOT NULL REFERENCES institutions(id),
    title           VARCHAR(120) NOT NULL,
    body            VARCHAR(1000) NOT NULL,
    audience        VARCHAR(10) NOT NULL,
    priority        VARCHAR(10) NOT NULL DEFAULT 'NORMAL',
    expires_at      TIMESTAMP WITH TIME ZONE,
    link_url        VARCHAR(500),
    attachment_url  VARCHAR(500),
    attachment_name VARCHAR(120),
    created_by      BIGINT NOT NULL REFERENCES accounts(id),
    created_at      TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by      BIGINT REFERENCES accounts(id),
    updated_at      TIMESTAMP WITH TIME ZONE,
    withdrawn_by    BIGINT REFERENCES accounts(id),
    withdrawn_at    TIMESTAMP WITH TIME ZONE,
    CONSTRAINT ck_notice_audience CHECK (audience IN ('TEACHERS', 'STUDENTS', 'BOTH')),
    CONSTRAINT ck_notice_priority CHECK (priority IN ('NORMAL', 'IMPORTANT'))
);
CREATE INDEX idx_institution_notices_inst ON institution_notices(institution_id, created_at DESC)
    WHERE withdrawn_at IS NULL;

-- Restrição opcional a turmas, cursos ou classes («12.ª classe»). Sem linhas = toda a escola.
CREATE TABLE institution_notice_targets (
    notice_id BIGINT NOT NULL REFERENCES institution_notices(id) ON DELETE CASCADE,
    kind      VARCHAR(10) NOT NULL,
    ref_id    BIGINT NOT NULL,
    PRIMARY KEY (notice_id, kind, ref_id),
    CONSTRAINT ck_notice_target_kind CHECK (kind IN ('CLASS', 'COURSE', 'GRADE'))
);

CREATE TABLE institution_notice_reads (
    notice_id  BIGINT NOT NULL REFERENCES institution_notices(id) ON DELETE CASCADE,
    account_id BIGINT NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    read_at    TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (notice_id, account_id)
);
CREATE INDEX idx_institution_notice_reads_account ON institution_notice_reads(account_id);

-- Auditoria mínima: quem emitiu, alterou ou retirou, e quando.
CREATE TABLE institution_notice_audit (
    id         BIGSERIAL PRIMARY KEY,
    notice_id  BIGINT NOT NULL REFERENCES institution_notices(id) ON DELETE CASCADE,
    account_id BIGINT NOT NULL REFERENCES accounts(id),
    action     VARCHAR(10) NOT NULL,
    at         TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_notice_audit_action CHECK (action IN ('CREATED', 'UPDATED', 'WITHDRAWN'))
);
CREATE INDEX idx_institution_notice_audit_notice ON institution_notice_audit(notice_id);
