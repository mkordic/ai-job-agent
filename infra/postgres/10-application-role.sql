\getenv app_password JOB_AGENT_DB_PASSWORD
CREATE ROLE job_agent LOGIN PASSWORD :'app_password';
GRANT CONNECT ON DATABASE job_agent TO job_agent;
GRANT USAGE, CREATE ON SCHEMA public TO job_agent;
