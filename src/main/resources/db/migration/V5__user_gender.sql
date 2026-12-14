-- Self-reported gender, asked together with the phone number. NULL for accounts that predate the question.
ALTER TABLE app_user ADD COLUMN gender text CHECK (gender IN ('FEMALE','MALE','OTHER','UNDISCLOSED'));
