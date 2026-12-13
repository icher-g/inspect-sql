-- Literal variants and mixed execution outcomes for one query pattern
SELECT CAST(7 AS INTEGER) AS result
SELECT CAST(9 AS INTEGER) AS result
SELECT CAST(11 AS INTEGER) AS result
SELECT CAST('not an integer' AS INTEGER) AS result
SELECT id, total FROM (VALUES (1, 18), (2, 45), (3, 95)) AS orders(id, total) WHERE total >= 20
SELECT id, total FROM (VALUES (1, 18), (2, 45), (3, 95)) AS orders(id, total) WHERE total >= 50
SELECT id, total FROM (VALUES (1, 18), (2, 45), (3, 95)) AS orders(id, total) WHERE total >= 100
SELECT id, total FROM (VALUES (1, 18), (2, 45), (3, 95)) AS orders(id, total) WHERE total > 50

-- Structural findings and compact queries for comparison
SELECT * FROM (VALUES (1, 'new'), (2, 'shipped')) AS orders(id, status)
SELECT id, status FROM (VALUES (1, 'new'), (2, 'shipped')) AS orders(id, status)
SELECT a.* FROM (VALUES (1), (2)) AS a(id) CROSS JOIN (VALUES (10), (20)) AS b(id)
SELECT a.* FROM (VALUES (1), (2)) AS a(id), (VALUES (10), (20)) AS b(id)
SELECT a.id, b.id FROM (VALUES (1), (2)) AS a(id) JOIN (VALUES (1), (3)) AS b(id) ON a.id = b.id
SELECT id FROM (VALUES (1), (2), (3)) AS orders(id) WHERE id IN (1, 2)
SELECT id FROM (VALUES (1), (2), (3)) AS orders(id) WHERE id IN (1, 2, 3)
SELECT id FROM (VALUES (1), (2), (3)) AS orders(id) WHERE id IN (1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47, 48, 49, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 60, 61, 62, 63, 64, 65, 66, 67, 68, 69, 70, 71, 72, 73, 74, 75, 76, 77, 78, 79, 80, 81, 82, 83, 84, 85, 86, 87, 88, 89, 90, 91, 92, 93, 94, 95, 96, 97, 98, 99, 100, 101)
SELECT COUNT(*) FROM (VALUES (1), (2), (3)) AS orders(id)

-- Relation inventory and CTEs
SELECT table_schema, COUNT(*) AS table_count FROM information_schema.tables GROUP BY table_schema ORDER BY table_schema
SELECT table_name FROM information_schema.tables WHERE LOWER(table_schema) = 'information_schema' ORDER BY table_name
SELECT table_name FROM information_schema.tables WHERE LOWER(table_schema) = 'public' ORDER BY table_name
SELECT DISTINCT table_type FROM information_schema.tables
SELECT table_name, COUNT(*) AS column_count FROM information_schema.columns WHERE LOWER(table_schema) = 'information_schema' GROUP BY table_name ORDER BY column_count DESC, table_name
SELECT table_name, column_name FROM information_schema.columns WHERE LOWER(column_name) LIKE 'table_%' ORDER BY table_name, column_name FETCH FIRST 5 ROWS ONLY
SELECT c.table_name, c.column_name FROM information_schema.columns AS c JOIN information_schema.tables AS t ON c.table_schema = t.table_schema AND c.table_name = t.table_name WHERE LOWER(t.table_schema) = 'information_schema' FETCH FIRST 5 ROWS ONLY
WITH available_tables AS (SELECT table_name FROM information_schema.tables WHERE LOWER(table_schema) = 'information_schema') SELECT COUNT(*) FROM available_tables

-- Aggregates, optional joins, subqueries, and paged results
SELECT status, SUM(total) AS amount FROM (VALUES ('new', 18), ('new', 45), ('shipped', 95)) AS orders(status, total) GROUP BY status
SELECT status, AVG(total) AS amount FROM (VALUES ('new', 18), ('new', 45), ('shipped', 95)) AS orders(status, total) GROUP BY status HAVING COUNT(*) > 1
SELECT MIN(total), MAX(total) FROM (VALUES (18), (45), (95)) AS orders(total)
SELECT DISTINCT status FROM (VALUES ('new'), ('shipped'), ('new')) AS orders(status) ORDER BY status
SELECT id, total FROM (VALUES (1, 18), (2, 45), (3, 95), (4, 10)) AS orders(id, total) ORDER BY total DESC OFFSET 1 ROWS FETCH NEXT 2 ROWS ONLY
SELECT id, CASE WHEN total >= 50 THEN 'large' ELSE 'small' END AS order_size FROM (VALUES (1, 18), (2, 45), (3, 95)) AS orders(id, total)
SELECT id, COALESCE(status, 'unknown') AS status FROM (VALUES (1, 'new'), (2, NULL)) AS orders(id, status)
SELECT id FROM (VALUES (1, 'new'), (2, NULL)) AS orders(id, status) WHERE status IS NULL
SELECT id FROM (VALUES (1, 'new'), (2, NULL)) AS orders(id, status) WHERE status IS NOT NULL
SELECT o.id, p.amount FROM (VALUES (1), (2)) AS o(id) LEFT JOIN (VALUES (1, 18), (3, 95)) AS p(order_id, amount) ON o.id = p.order_id
SELECT o.id FROM (VALUES (1), (2), (3)) AS o(id) WHERE EXISTS (SELECT 1 FROM (VALUES (1), (3)) AS paid(order_id) WHERE paid.order_id = o.id)
SELECT id FROM (VALUES (1, 18), (2, 45), (3, 95)) AS orders(id, total) WHERE total > (SELECT AVG(amount) FROM (VALUES (20), (60)) AS limits(amount))
SELECT id, ROW_NUMBER() OVER (ORDER BY total DESC) AS position_in_workload FROM (VALUES (1, 18), (2, 45), (3, 95)) AS orders(id, total)
SELECT id FROM (VALUES (1), (2)) AS first_group(id) UNION ALL SELECT id FROM (VALUES (3), (4)) AS second_group(id)

-- SQL the database can execute even when the analyzer cannot describe it
EXPLAIN SELECT 42
