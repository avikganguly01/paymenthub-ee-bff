CREATE TABLE oauth_client_details (
  client_id VARCHAR(128) NOT NULL,
  resource_ids VARCHAR(256) DEFAULT NULL,
  client_secret VARCHAR(256) DEFAULT NULL,
  scope VARCHAR(256) DEFAULT NULL,
  authorized_grant_types VARCHAR(256) DEFAULT NULL,
  web_server_redirect_uri VARCHAR(256) DEFAULT NULL,
  authorities VARCHAR(256) DEFAULT NULL,
  access_token_validity INTEGER DEFAULT NULL,
  refresh_token_validity INTEGER DEFAULT NULL,
  additional_information VARCHAR(4096) DEFAULT NULL,
  autoapprove BOOLEAN NULL DEFAULT NULL,
  PRIMARY KEY (client_id)
);

INSERT INTO oauth_client_details (client_id, resource_ids, scope, authorized_grant_types, access_token_validity, refresh_token_validity)
VALUES ('client', '${identityProviderResourceId},${tenantDatabase}', 'identity', 'password,refresh_token', ${userAccessTokenValidity}, ${userRefreshTokenValidity});
