ALTER TABLE ai_tasks
    ADD COLUMN reply_review_json JSON NULL COMMENT '章节讨论发布前校验的请求、候选、依据及处理结果';
