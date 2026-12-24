ALTER TABLE members
  ADD COLUMN google_subject VARBINARY(255)
    GENERATED ALWAYS AS (CASE
      WHEN oidc_issuer IN (_binary'https://accounts.google.com', _binary'accounts.google.com')
      THEN oidc_subject ELSE NULL END) STORED,
  ADD UNIQUE KEY uq_member_google_subject (google_subject);
