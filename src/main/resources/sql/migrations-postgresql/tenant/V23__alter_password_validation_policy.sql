ALTER TABLE m_staff
ADD COLUMN image_id BIGINT NULL,
ADD CONSTRAINT FK_m_staff_m_image FOREIGN KEY (image_id) REFERENCES m_image (id);

-- ponytail: PostgreSQL has no implicit '' default for NOT NULL, so existing rows get '' and the default is dropped again.
ALTER TABLE m_password_validation_policy ADD COLUMN key VARCHAR(255) NOT NULL DEFAULT '';
ALTER TABLE m_password_validation_policy ALTER COLUMN key DROP DEFAULT;

UPDATE m_password_validation_policy SET key='simple' where id=1;
UPDATE m_password_validation_policy SET key='secure' where id=2;

ALTER TABLE m_group ADD COLUMN account_no VARCHAR(20) NOT NULL DEFAULT '';
ALTER TABLE m_group ALTER COLUMN account_no DROP DEFAULT;
UPDATE m_group set account_no = lpad(id::text,9,'0');

ALTER TABLE m_code_value ADD COLUMN is_active BOOLEAN NOT NULL DEFAULT true;

alter table m_code_value add is_mandatory boolean not null default false;
