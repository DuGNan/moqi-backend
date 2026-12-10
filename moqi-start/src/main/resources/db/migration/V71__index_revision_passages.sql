-- Derived evidence only. Release membership is checked at read time, including after rollback.
CREATE TABLE chapter_revision_passages (
    revision_id BIGINT NOT NULL COMMENT '正文修订标识',
    start_offset INT UNSIGNED NOT NULL COMMENT '段落在修订原文中的零基字符偏移',
    passage_text VARCHAR(320) NOT NULL COMMENT '行内切片原文，最多三百二十个字符',
    PRIMARY KEY (revision_id, start_offset),
    FULLTEXT KEY ft_revision_passage (passage_text) WITH PARSER ngram,
    CONSTRAINT fk_revision_passage_revision FOREIGN KEY (revision_id) REFERENCES chapter_prose_revisions (id)
        ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='正文修订段落派生索引';

DELIMITER $$
CREATE PROCEDURE moqi_index_revision_passages(IN revision_key BIGINT, IN prose LONGTEXT)
BEGIN
    DECLARE pos INT UNSIGNED DEFAULT 1;
    DECLARE prose_size INT UNSIGNED DEFAULT 0;
    DECLARE part VARCHAR(320);
    DECLARE line_break INT;
    SET prose_size = CHAR_LENGTH(prose);
    WHILE pos <= prose_size DO
        SET part = SUBSTRING(prose, pos, 320);
        SET line_break = LOCATE(CHAR(10), part);
        IF line_break > 0 THEN
            SET part = LEFT(part, line_break - 1);
        END IF;
        IF CHAR_LENGTH(TRIM(TRAILING CHAR(13) FROM part)) > 0 THEN
            INSERT INTO chapter_revision_passages(revision_id, start_offset, passage_text)
            VALUES(revision_key, pos - 1, TRIM(TRAILING CHAR(13) FROM part));
        END IF;
        SET pos = pos + CHAR_LENGTH(part) + IF(line_break > 0, 1, 0);
    END WHILE;
END$$

CREATE TRIGGER moqi_index_inserted_revision AFTER INSERT ON chapter_prose_revisions
FOR EACH ROW CALL moqi_index_revision_passages(NEW.id, NEW.content)$$

CREATE TRIGGER moqi_index_edited_revision AFTER UPDATE ON chapter_prose_revisions
FOR EACH ROW
BEGIN
    IF BINARY NEW.content_hash <> BINARY OLD.content_hash THEN
        DELETE FROM chapter_revision_passages WHERE revision_id = NEW.id;
        CALL moqi_index_revision_passages(NEW.id, NEW.content);
    END IF;
END$$

CREATE PROCEDURE moqi_backfill_revision_passages()
BEGIN
    DECLARE finished BOOLEAN DEFAULT FALSE;
    DECLARE revision_key BIGINT;
    DECLARE prose LONGTEXT;
    DECLARE revisions CURSOR FOR SELECT id, content FROM chapter_prose_revisions ORDER BY id;
    DECLARE CONTINUE HANDLER FOR NOT FOUND SET finished = TRUE;
    OPEN revisions;
    for_each_revision: LOOP
        FETCH revisions INTO revision_key, prose;
        IF finished THEN
            LEAVE for_each_revision;
        END IF;
        IF NOT EXISTS (SELECT 1 FROM chapter_revision_passages WHERE revision_id = revision_key) THEN
            CALL moqi_index_revision_passages(revision_key, prose);
        END IF;
    END LOOP;
    CLOSE revisions;
END$$
DELIMITER ;

CALL moqi_backfill_revision_passages();
DROP PROCEDURE moqi_backfill_revision_passages;
