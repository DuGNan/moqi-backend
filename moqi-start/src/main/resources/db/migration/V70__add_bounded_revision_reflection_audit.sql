ALTER TABLE bounded_chapter_revisions
    ADD COLUMN trigger_mode VARCHAR(32) NOT NULL DEFAULT 'manual' COMMENT '触发方式：手动或整章自动单轮修订',
    ADD COLUMN initial_content LONGTEXT NULL COMMENT '自动反思前的初稿完整正文快照',
    ADD COLUMN revised_content LONGTEXT NULL COMMENT '单轮有界修订产出的完整正文快照';
