-- PHEE-554: the importer re-imports a record after a replaced stream thread or a dead-letter replay. A JOB record was
-- inserted as a new task row each time, with no key to stop it. The record's Zeebe position, with the workflow
-- instance key, identifies it: the importer skips a task whose (instance, position) is already stored.
-- Rows imported before this have no position (NULL), which the unique key allows any number of.
ALTER TABLE `tasks` ADD COLUMN `RECORD_POSITION` bigint(20) DEFAULT NULL;

CREATE UNIQUE INDEX `uk_tasks_instance_position` ON `tasks` (`WORKFLOW_INSTANCE_KEY`, `RECORD_POSITION`);
