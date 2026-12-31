package com.college.utils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class DbUtils implements ApplicationRunner {

    private static final Logger LOGGER = LoggerFactory.getLogger(DbUtils.class);
    private final JdbcTemplate jdbcTemplate;

    public DbUtils(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void run(ApplicationArguments args) {
        jdbcTemplate.execute("CREATE SCHEMA IF NOT EXISTS \"" + Definitions.TEAM_NAME + "\"");
        if (!isTeamSchemaActive()) {
            throw new IllegalStateException("Cannot use the team schema. Check PostgreSQL permissions.");
        }
        createTables();
        LOGGER.info("Team schema is ready: {}", Definitions.TEAM_NAME);
    }

    // נקראת בכל הפעלה של השרת. IF NOT EXISTS שומר על הטבלאות והנתונים הקיימים.
    private void createTables() {
        createUsersTable();
        createProposalsTable();
        createDelegationsTable();
        createVotesTable();
    }

    // מי רשום במערכת. נשמר רק גיבוב של הסיסמה, לא הסיסמה עצמה.
    private void createUsersTable() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS users (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    username VARCHAR(30) NOT NULL,
                    full_name VARCHAR(60) NOT NULL,
                    password_hash VARCHAR(255) NOT NULL,
                    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                    CONSTRAINT users_username_not_blank CHECK (btrim(username) <> ''),
                    CONSTRAINT users_full_name_not_blank CHECK (btrim(full_name) <> '')
                )""");
        // Segev ו-segev נחשבים אותו שם משתמש.
        jdbcTemplate.execute(
                "CREATE UNIQUE INDEX IF NOT EXISTS users_username_unique ON users (lower(username))");
    }

    // על מה מצביעים ומתי. שדות final_ מתמלאים פעם אחת, כשההצבעה נסגרת.
    private void createProposalsTable() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS proposals (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    title VARCHAR(120) NOT NULL,
                    description TEXT NOT NULL,
                    topic VARCHAR(40) NOT NULL,
                    created_by BIGINT NOT NULL REFERENCES users (id),
                    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                    opens_at TIMESTAMPTZ NOT NULL,
                    closes_at TIMESTAMPTZ NOT NULL,
                    final_for INTEGER,
                    final_against INTEGER,
                    final_uncounted INTEGER,
                    CONSTRAINT proposals_title_not_blank CHECK (btrim(title) <> ''),
                    CONSTRAINT proposals_closes_after_opens CHECK (closes_at > opens_at),
                    CONSTRAINT proposals_final_all_or_none
                        CHECK (num_nulls(final_for, final_against, final_uncounted) IN (0, 3))
                )""");
        jdbcTemplate.execute(
                "CREATE INDEX IF NOT EXISTS proposals_closes_at_index ON proposals (closes_at)");
    }

    // מי בחר במי כנציג. delegator_id הוא המפתח, ולכן לכל חבר יש לכל היותר נציג אחד.
    // מעגל ארוך יותר (א בוחר בב וב בוחר בא) ייבדק בקוד השרת.
    private void createDelegationsTable() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS delegations (
                    delegator_id BIGINT PRIMARY KEY REFERENCES users (id),
                    delegate_id BIGINT NOT NULL REFERENCES users (id),
                    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                    CONSTRAINT delegations_not_to_self CHECK (delegator_id <> delegate_id)
                )""");
        jdbcTemplate.execute(
                "CREATE INDEX IF NOT EXISTS delegations_delegate_index ON delegations (delegate_id)");
    }

    // הצבעות אישיות בלבד. המפתח הכפול מבטיח הצבעה אחת לכל חבר בכל הצעה.
    private void createVotesTable() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS votes (
                    proposal_id BIGINT NOT NULL REFERENCES proposals (id),
                    user_id BIGINT NOT NULL REFERENCES users (id),
                    choice VARCHAR(7) NOT NULL,
                    voted_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                    PRIMARY KEY (proposal_id, user_id),
                    CONSTRAINT votes_choice_valid CHECK (choice IN ('FOR', 'AGAINST'))
                )""");
    }

    public boolean isTeamSchemaActive() {
        String schema = jdbcTemplate.queryForObject("SELECT current_schema()", String.class);
        return Definitions.TEAM_NAME.equals(schema);
    }
}
