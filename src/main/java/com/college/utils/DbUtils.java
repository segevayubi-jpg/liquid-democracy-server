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
    // הסדר חשוב: טבלה נוצרת רק אחרי הטבלאות שהיא מפנה אליהן.
    private void createTables() {
        removeFirstVersionTables();

        // משתמשים והצעות
        createCommunitiesTable();
        createUsersTable();
        createSessionsTable();
        createProposalsTable();

        // מנוע ההצבעה
        createDelegationsTable();
        createVotesTable();
        createVoteEventsTable();

        // סימולציה
        createSimulationRunsTable();
        createSimulationEventsTable();
    }

    // הגרסה הראשונה כללה 4 טבלאות בלי קהילות, ו-IF NOT EXISTS לא מוסיף עמודות לטבלה קיימת.
    // לכן מוחקים אותן פעם אחת, ורק אם כולן ריקות. אם יש בהן נתונים השרת נעצר ולא מוחק דבר.
    private void removeFirstVersionTables() {
        boolean firstVersion = queryBoolean("""
                SELECT EXISTS (SELECT 1 FROM information_schema.tables
                               WHERE table_schema = current_schema() AND table_name = 'users')
                   AND NOT EXISTS (SELECT 1 FROM information_schema.columns
                                   WHERE table_schema = current_schema() AND table_name = 'users'
                                     AND column_name = 'community_id')""");
        if (!firstVersion) {
            return;
        }
        // הצעה, האצלה והצבעה חייבות להפנות למשתמש, ולכן אם אין משתמשים גם השאר ריקות.
        if (queryBoolean("SELECT EXISTS (SELECT 1 FROM users)")) {
            throw new IllegalStateException(
                    "The first version of the tables contains data, so it was not replaced.");
        }
        jdbcTemplate.execute("DROP TABLE IF EXISTS votes, delegations, proposals, users");
        LOGGER.info("Replaced the empty first version tables in {}", Definitions.TEAM_NAME);
    }

    private boolean queryBoolean(String sql) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject(sql, Boolean.class));
    }

    // ---------- משתמשים והצעות ----------

    // קהילה מפרידה בין חברים אמיתיים, תרחיש ארבעת החברים והחברים המדומים.
    private void createCommunitiesTable() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS communities (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    name VARCHAR(80) NOT NULL UNIQUE,
                    kind VARCHAR(10) NOT NULL,
                    CONSTRAINT communities_kind_valid CHECK (kind IN ('CAMPUS', 'SCENARIO', 'SIMULATION'))
                )""");
    }

    // נשמר רק גיבוב של הסיסמה. לחבר מדומה אין סיסמה, ולכן הוא לא יכול להתחבר.
    private void createUsersTable() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS users (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    community_id BIGINT NOT NULL REFERENCES communities (id),
                    username VARCHAR(30) NOT NULL,
                    display_name VARCHAR(60) NOT NULL,
                    password_hash VARCHAR(255),
                    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                    CONSTRAINT users_username_not_blank CHECK (btrim(username) <> ''),
                    CONSTRAINT users_display_name_not_blank CHECK (btrim(display_name) <> ''),
                    CONSTRAINT users_id_community_unique UNIQUE (id, community_id)
                )""");
        // Segev ו-segev נחשבים אותו שם משתמש.
        jdbcTemplate.execute(
                "CREATE UNIQUE INDEX IF NOT EXISTS users_username_unique ON users (lower(username))");
        jdbcTemplate.execute(
                "CREATE INDEX IF NOT EXISTS users_community_index ON users (community_id)");
    }

    // מי מחובר עכשיו. העוגייה מחזיקה מזהה אקראי, ובטבלה נשמר רק הגיבוב שלו.
    private void createSessionsTable() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS sessions (
                    token_hash VARCHAR(64) PRIMARY KEY,
                    user_id BIGINT NOT NULL REFERENCES users (id),
                    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                    expires_at TIMESTAMPTZ NOT NULL
                )""");
        jdbcTemplate.execute(
                "CREATE INDEX IF NOT EXISTS sessions_user_index ON sessions (user_id)");
    }

    // version עולה בכל שינוי בספירה, כדי שהלוח החי יתעלם מעדכון ישן.
    // finalized_at ושדות final_ מתמלאים יחד, פעם אחת, כשההצבעה נסגרת.
    // author_id יכול להיות מקהילה אחרת: חבר אמיתי מפרסם הצעה בקהילה המדומה.
    private void createProposalsTable() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS proposals (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    community_id BIGINT NOT NULL REFERENCES communities (id),
                    author_id BIGINT NOT NULL REFERENCES users (id),
                    title VARCHAR(120) NOT NULL,
                    description TEXT NOT NULL,
                    topic VARCHAR(40) NOT NULL,
                    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                    opens_at TIMESTAMPTZ NOT NULL,
                    closes_at TIMESTAMPTZ NOT NULL,
                    version BIGINT NOT NULL DEFAULT 0,
                    finalized_at TIMESTAMPTZ,
                    final_for INTEGER,
                    final_against INTEGER,
                    final_uncounted INTEGER,
                    CONSTRAINT proposals_title_not_blank CHECK (btrim(title) <> ''),
                    CONSTRAINT proposals_closes_after_opens CHECK (closes_at > opens_at),
                    CONSTRAINT proposals_final_all_or_none CHECK (
                        num_nulls(finalized_at, final_for, final_against, final_uncounted) IN (0, 4))
                )""");
        jdbcTemplate.execute(
                "CREATE INDEX IF NOT EXISTS proposals_community_index ON proposals (community_id)");
        // לסגירה האוטומטית: רק הצעות שעוד לא נסגרו.
        jdbcTemplate.execute("""
                CREATE INDEX IF NOT EXISTS proposals_open_closes_at_index
                ON proposals (closes_at) WHERE finalized_at IS NULL""");
    }

    // ---------- מנוע ההצבעה ----------

    // delegator_id הוא המפתח, ולכן לכל חבר יש לכל היותר נציג אחד.
    // ההפניה הכפולה (חבר + קהילה) מבטיחה ששניהם מאותה קהילה.
    // מעגל ארוך יותר (א בוחר בב וב בוחר בא) ייבדק בקוד השרת.
    private void createDelegationsTable() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS delegations (
                    delegator_id BIGINT PRIMARY KEY,
                    delegate_id BIGINT NOT NULL,
                    community_id BIGINT NOT NULL,
                    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                    CONSTRAINT delegations_not_to_self CHECK (delegator_id <> delegate_id),
                    CONSTRAINT delegations_delegator_fk FOREIGN KEY (delegator_id, community_id)
                        REFERENCES users (id, community_id),
                    CONSTRAINT delegations_delegate_fk FOREIGN KEY (delegate_id, community_id)
                        REFERENCES users (id, community_id)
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
                    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                    PRIMARY KEY (proposal_id, user_id),
                    CONSTRAINT votes_choice_valid CHECK (choice IN ('FOR', 'AGAINST'))
                )""");
    }

    // יומן: מה קרה בהצעה, כמה קולות זזו והספירה אחרי. seq הוא מספר האירוע בתוך ההצעה.
    // votes_changed הם קולות שתוצאתם השתנתה, ו-votes_rerouted הם קולות שרק החליפו נציג.
    private void createVoteEventsTable() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS vote_events (
                    proposal_id BIGINT NOT NULL REFERENCES proposals (id),
                    seq INTEGER NOT NULL,
                    type VARCHAR(20) NOT NULL,
                    actor_id BIGINT NOT NULL REFERENCES users (id),
                    choice VARCHAR(7),
                    delegate_id BIGINT REFERENCES users (id),
                    votes_changed INTEGER NOT NULL,
                    votes_rerouted INTEGER NOT NULL,
                    for_after INTEGER NOT NULL,
                    against_after INTEGER NOT NULL,
                    uncounted_after INTEGER NOT NULL,
                    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                    PRIMARY KEY (proposal_id, seq),
                    CONSTRAINT vote_events_type_valid CHECK (
                        type IN ('VOTE', 'CANCEL_VOTE', 'SET_DELEGATE', 'CANCEL_DELEGATE')),
                    CONSTRAINT vote_events_choice_valid CHECK (choice IN ('FOR', 'AGAINST')),
                    CONSTRAINT vote_events_choice_only_for_vote CHECK (
                        (type = 'VOTE') = (choice IS NOT NULL)),
                    CONSTRAINT vote_events_delegate_only_for_set CHECK (
                        (type = 'SET_DELEGATE') = (delegate_id IS NOT NULL))
                )""");
    }

    // ---------- סימולציה ----------

    // ריצה אחת לכל הצעה. האינדקס מבטיח שרק ריצה אחת במערכת פעילה בכל רגע.
    private void createSimulationRunsTable() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS simulation_runs (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    proposal_id BIGINT NOT NULL UNIQUE REFERENCES proposals (id),
                    seed BIGINT NOT NULL,
                    status VARCHAR(10) NOT NULL DEFAULT 'RUNNING',
                    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                    CONSTRAINT simulation_runs_status_valid CHECK (
                        status IN ('RUNNING', 'COMPLETED', 'STOPPED'))
                )""");
        jdbcTemplate.execute("""
                CREATE UNIQUE INDEX IF NOT EXISTS simulation_runs_one_running
                ON simulation_runs (status) WHERE status = 'RUNNING'""");
    }

    // התסריט המלא נשמר לפני ההתחלה. status מאפשר למנוע לדלג על אירוע שכבר בוצע.
    private void createSimulationEventsTable() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS simulation_events (
                    run_id BIGINT NOT NULL REFERENCES simulation_runs (id),
                    seq INTEGER NOT NULL,
                    due_at TIMESTAMPTZ NOT NULL,
                    action VARCHAR(20) NOT NULL,
                    actor_id BIGINT NOT NULL REFERENCES users (id),
                    choice VARCHAR(7),
                    delegate_id BIGINT REFERENCES users (id),
                    status VARCHAR(10) NOT NULL DEFAULT 'PENDING',
                    PRIMARY KEY (run_id, seq),
                    CONSTRAINT simulation_events_action_valid CHECK (
                        action IN ('VOTE', 'CANCEL_VOTE', 'SET_DELEGATE', 'CANCEL_DELEGATE')),
                    CONSTRAINT simulation_events_choice_valid CHECK (choice IN ('FOR', 'AGAINST')),
                    CONSTRAINT simulation_events_choice_only_for_vote CHECK (
                        (action = 'VOTE') = (choice IS NOT NULL)),
                    CONSTRAINT simulation_events_delegate_only_for_set CHECK (
                        (action = 'SET_DELEGATE') = (delegate_id IS NOT NULL)),
                    CONSTRAINT simulation_events_status_valid CHECK (
                        status IN ('PENDING', 'DONE', 'FAILED'))
                )""");
    }

    public boolean isTeamSchemaActive() {
        String schema = jdbcTemplate.queryForObject("SELECT current_schema()", String.class);
        return Definitions.TEAM_NAME.equals(schema);
    }
}
