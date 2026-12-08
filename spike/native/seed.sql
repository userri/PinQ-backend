-- 스파이크 부하용 시드: 오늘 포함 30일 × 하루 5문항 = 기사 150 · 퀴즈 150 · 보기 600.
-- 스키마는 JVM 을 DDL_AUTO=update 로 1회 기동해 만든 뒤 넣는다. 내용은 더미다.
SET SESSION cte_max_recursion_depth = 1000;
INSERT INTO news_article (id, created_at, updated_at, category, published_at, source, title, url)
WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 150)
SELECT i, NOW(6), NOW(6),
       ELT(1 + i % 5, 'EXCHANGE_RATE', 'INFLATION', 'INTEREST_RATE', 'REAL_ESTATE', 'STOCK'),
       NOW(6) - INTERVAL (i DIV 5) DAY, '스파이크경제', CONCAT('스파이크 기사 ', i), CONCAT('https://example.com/spike/', i)
FROM n;

INSERT INTO quiz (id, created_at, updated_at, category, explanation, keyword, question, quiz_date, article_id)
SELECT id, NOW(6), NOW(6), category, CONCAT('해설 ', id, ' — 금리가 오르면 채권 가격은 내려간다.'), CONCAT('키워드', id),
       CONCAT('문항 ', id, ': 기준금리 인상이 채권 가격에 주는 영향은?'), CURDATE() - INTERVAL ((id - 1) DIV 5) DAY, id
FROM news_article;

INSERT INTO choice (created_at, updated_at, is_answer, content, order_num, quiz_id)
WITH RECURSIVE o(k) AS (SELECT 1 UNION ALL SELECT k + 1 FROM o WHERE k < 4)
SELECT NOW(6), NOW(6), k = 1, CONCAT('보기 ', k, ' (문항 ', q.id, ')'), k, q.id
FROM quiz q CROSS JOIN o;
