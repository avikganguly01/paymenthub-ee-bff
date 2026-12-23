--
-- Licensed to the Apache Software Foundation (ASF) under one
-- or more contributor license agreements. See the NOTICE file
-- distributed with this work for additional information
-- regarding copyright ownership. The ASF licenses this file
-- to you under the Apache License, Version 2.0 (the
-- "License"); you may not use this file except in compliance
-- with the License. You may obtain a copy of the License at
--
-- http://www.apache.org/licenses/LICENSE-2.0
--
-- Unless required by applicable law or agreed to in writing,
-- software distributed under the License is distributed on an
-- "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
-- KIND, either express or implied. See the License for the
-- specific language governing permissions and limitations
-- under the License.
--

ALTER TABLE m_group DROP CONSTRAINT FK_m_group_level;
ALTER TABLE m_group ALTER COLUMN external_id TYPE VARCHAR(100);
ALTER TABLE m_group ALTER COLUMN external_id DROP NOT NULL;
ALTER TABLE m_group ALTER COLUMN external_id SET DEFAULT NULL;
ALTER TABLE m_group ALTER COLUMN status_enum TYPE INTEGER;
ALTER TABLE m_group ALTER COLUMN status_enum SET NOT NULL;
ALTER TABLE m_group ALTER COLUMN status_enum SET DEFAULT 300;
ALTER TABLE m_group RENAME COLUMN name TO display_name;
ALTER TABLE m_group ALTER COLUMN display_name TYPE VARCHAR(100);
ALTER TABLE m_group ALTER COLUMN display_name SET NOT NULL;
ALTER TABLE m_group ALTER COLUMN level_id TYPE INTEGER;
ALTER TABLE m_group ALTER COLUMN level_id SET NOT NULL;
ALTER TABLE m_group ADD CONSTRAINT FK_m_group_level FOREIGN KEY (level_id) REFERENCES m_group_level (id);

ALTER TABLE m_group
DROP COLUMN is_deleted,
ADD COLUMN activation_date DATE NULL DEFAULT NULL;
