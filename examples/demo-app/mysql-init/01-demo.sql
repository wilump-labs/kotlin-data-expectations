USE expectations_demo;
CREATE TABLE demo_marker (marker VARCHAR(64) NOT NULL);
INSERT INTO demo_marker VALUES ('kdata-expectations-local-demo-2026-v1');
CREATE USER 'demo_reader'@'%' IDENTIFIED BY 'local-demo-reader';
GRANT SELECT ON expectations_demo.* TO 'demo_reader'@'%';
