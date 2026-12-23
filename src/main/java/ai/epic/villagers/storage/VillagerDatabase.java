package ai.epic.villagers.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Owns the embedded SQLite database {@code villagers.db} in the plugin's data folder, which holds
 * the growing, village-keyed state: residents, replacement debts, farm plots, quarries, stumps, wall
 * plans, village plans, players' saplings, characters' dispositions and villages' names. The store classes ({@code VillagerResidentRoster},
 * {@code VillagerFarmPlotStore}, {@code VillagerQuarryStore}, {@code VillagerStumpStore},
 * {@code VillagerWallPlanStore}, {@code VillagerVillagePlanStore},
 * {@code VillagerReplacementDebtStore}, {@code VillagerPlayerSaplings},
 * {@code VillagerDispositionStore}) own their rows and their
 * meaning; this class owns the connection, the schema and the transaction, so that one village's
 * records change, or are forgotten, together.
 *
 * <p>The driver is the {@code org.xerial:sqlite-jdbc} Paper ships in its server libraries, so
 * Villagers bundles none; tests supply the same version at test runtime only. The database runs in
 * WAL mode with {@code synchronous=NORMAL} for ordinary changes. {@link #writeDurable} temporarily
 * selects {@code FULL} for operations whose consumer needs a confirmed disk commit.</p>
 *
 * <p>The gameplay connection belongs to the server thread. {@link VillageJournalStorage} recovers
 * public village history before startup reset and creates a separate connection for the publication
 * worker. Each connection is used serially by its owner. {@link #write} commits on success and rolls
 * back on failure. A nested write joins its caller's transaction. Database I/O failures surface as an
 * {@link IOException}. A file written by a newer schema is refused at {@link #open} rather than
 * guessed at; tables added since schema 1 are created when missing at each open instead of
 * bumping the schema. Older village-wide farm frame waits retain unknown plot coordinates. Older felling records gain an open
 * {@code collection_closed} mark. The player ground edit and typed mob
 * damage tables are created empty; earlier mixed-cause repair rows remain historical. {@link #close} ends the connection at plugin disable, which checkpoints the WAL.</p>
 */
public final class VillagerDatabase implements AutoCloseable {
    /** The file name in the plugin's data folder. */
    public static final String FILE_NAME = "villagers.db";
    /** The schema this build writes, kept in SQLite's {@code user_version}. */
    static final int SCHEMA_VERSION = 1;

    /** The three bounded public village publication tables also used by the isolated journal writer. */
    static final List<String> VILLAGE_PUBLICATION_SCHEMA = List.of(
        """
        CREATE TABLE IF NOT EXISTS village_event_journal (
            sequence INTEGER PRIMARY KEY, event_id TEXT NOT NULL UNIQUE,
            world_id TEXT NOT NULL, village_key TEXT NOT NULL, payload BLOB NOT NULL, payload_hash TEXT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS village_event_gaps (
            sequence INTEGER PRIMARY KEY, reason TEXT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS village_event_journal_state (
            id INTEGER PRIMARY KEY CHECK(id=1), source_id TEXT NOT NULL,
            head INTEGER NOT NULL, session_open INTEGER NOT NULL)"""
    );

    /** The ground journal: what a witnessed blast or Enderman removed, the cause one of {@code VillagerGroundDamageStore.Cause}. */
    private static final String MOB_GROUND_DAMAGE = """
        CREATE TABLE IF NOT EXISTS mob_ground_damage (
            village_key TEXT NOT NULL, world_id TEXT NOT NULL, x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL,
            original_block_data TEXT NOT NULL, cause TEXT NOT NULL CHECK(cause IN ('CREEPER','ENDERMAN','EXPLOSION')),
            approach_failed_tick INTEGER NOT NULL DEFAULT -1,
            approach_failures INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY (village_key, x, y, z))""";
    private static final String MOB_GROUND_DAMAGE_INDEX =
        "CREATE INDEX IF NOT EXISTS mob_ground_damage_position ON mob_ground_damage(world_id, x, y, z)";

    private static final List<String> SCHEMA = List.of(
        """
        CREATE TABLE meta (name TEXT PRIMARY KEY, value TEXT NOT NULL)""",
        """
        CREATE TABLE residents (
            bed_slot_key TEXT PRIMARY KEY, identity_id TEXT NOT NULL, world_id TEXT NOT NULL,
            bed_x INTEGER NOT NULL, bed_y INTEGER NOT NULL, bed_z INTEGER NOT NULL,
            profession TEXT NOT NULL, gender TEXT NOT NULL, schedule TEXT NOT NULL,
            identity_name TEXT NOT NULL, created_at_millis INTEGER NOT NULL)""",
        """
        CREATE TABLE replacement_debts (
            bed_slot_key TEXT PRIMARY KEY, replacement_id TEXT NOT NULL, world_id TEXT NOT NULL,
            bed_x INTEGER NOT NULL, bed_y INTEGER NOT NULL, bed_z INTEGER NOT NULL,
            profession TEXT NOT NULL, gender TEXT NOT NULL, schedule TEXT NOT NULL,
            deceased_name TEXT NOT NULL, replacement_name TEXT NOT NULL,
            recorded_at_millis INTEGER NOT NULL, eligible_at_millis INTEGER NOT NULL,
            provisioning_started INTEGER NOT NULL, deceased_profession TEXT NOT NULL)""",
        """
        CREATE TABLE farm_plots (
            village_key TEXT NOT NULL, min_x INTEGER NOT NULL, min_z INTEGER NOT NULL,
            level INTEGER NOT NULL, size TEXT NOT NULL, crop TEXT NOT NULL, built INTEGER NOT NULL)""",
        "CREATE INDEX farm_plots_village ON farm_plots (village_key)",
        """
        CREATE TABLE quarries (
            village_key TEXT PRIMARY KEY, x INTEGER NOT NULL, z INTEGER NOT NULL,
            surface_y INTEGER NOT NULL, direction INTEGER NOT NULL, bottom_y INTEGER NOT NULL,
            next_cell INTEGER NOT NULL, stair_ended INTEGER NOT NULL)""",
        """
        CREATE TABLE stumps (
            village_key TEXT NOT NULL, world_id TEXT NOT NULL, x INTEGER NOT NULL,
            base_y INTEGER NOT NULL, z INTEGER NOT NULL, kind TEXT NOT NULL, height INTEGER NOT NULL,
            stand_x INTEGER NOT NULL, stand_z INTEGER NOT NULL)""",
        "CREATE INDEX stumps_village ON stumps (village_key)",
        """
        CREATE TABLE walls (
            village_key TEXT PRIMARY KEY, rules_version INTEGER NOT NULL, shape TEXT NOT NULL,
            base TEXT NOT NULL, top TEXT NOT NULL, gate TEXT NOT NULL, light TEXT NOT NULL,
            post TEXT NOT NULL, columns TEXT NOT NULL)""",
        "CREATE TABLE village_plans (village_key TEXT PRIMARY KEY, plan BLOB NOT NULL)",
        """
        CREATE TABLE player_saplings (
            world_id TEXT NOT NULL, x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL,
            PRIMARY KEY (world_id, x, y, z))"""
    );

    /**
     * Tables added after schema 1 without a version bump (characters' dispositions, Villagers API 2.5; their friends and
     * pastimes, API 3.3;
     * how long each unbuilt farm plot has waited for an item, and whether it is farmed dry; the cells an
     * explosion emptied inside a village, to be mended; the names a consumer gives villages, Villagers
     * API 2.14; the stairs a quarry's pit has begun, a quarry's iron branch, and the quarries a village left for a new
     * site):
     * created when missing at every open, so a file a newer build touched still opens in an older
     * build, which only checks {@code user_version} and ignores tables it does not know.
     */
    private static final List<String> ADDITIVE = List.of(
        // A place in a village that stands for the bed a guest does not have, and the residents still on the road to
        // their new village (VillagerRelocations).
        """
        CREATE TABLE IF NOT EXISTS guest_slots (
            bed_slot_key TEXT PRIMARY KEY, village_key TEXT NOT NULL, world_id TEXT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS relocations (
            identity_id TEXT PRIMARY KEY, world_id TEXT NOT NULL, village_key TEXT NOT NULL, from_village TEXT NOT NULL,
            request_id TEXT NOT NULL)""",
        // The Core actor of a resident that changed beds, whose id is no longer the one its bed derives (VillagerResidentRoster).
        """
        CREATE TABLE IF NOT EXISTS resident_bodies (
            bed_slot_key TEXT PRIMARY KEY, actor_id TEXT NOT NULL, world_id TEXT NOT NULL)""",
        // The beds of villages an operator had forgotten, and the characters removed with them (VillagerVillageForget).
        """
        CREATE TABLE IF NOT EXISTS forgotten_beds (
            bed_slot_key TEXT PRIMARY KEY, village_key TEXT NOT NULL, world_id TEXT NOT NULL,
            x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL, forgotten_second INTEGER NOT NULL)""",
        // The residents last read as standing on a perch, held for their way out across a restart (VillagerPerchedStore).
        """
        CREATE TABLE IF NOT EXISTS perched_residents (
            actor_id TEXT PRIMARY KEY, world_id TEXT NOT NULL)""",
        // Keep older two-column writers usable. A replaced or deleted reading loses its character stamp,
        // including a world reset or an old binary writing the same actor after rollback.
        "CREATE TABLE IF NOT EXISTS perched_characters (actor_id TEXT PRIMARY KEY, identity_id TEXT NOT NULL)",
        """
        CREATE TRIGGER IF NOT EXISTS perched_reading_insert AFTER INSERT ON perched_residents
        BEGIN DELETE FROM perched_characters WHERE actor_id=NEW.actor_id; END""",
        """
        CREATE TRIGGER IF NOT EXISTS perched_reading_delete AFTER DELETE ON perched_residents
        BEGIN DELETE FROM perched_characters WHERE actor_id=OLD.actor_id; END""",
        """
        CREATE TABLE IF NOT EXISTS forgotten_identities (
            identity_id TEXT PRIMARY KEY, village_key TEXT NOT NULL, world_id TEXT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS gift_receipt_journal (
            sequence INTEGER PRIMARY KEY, event_id TEXT NOT NULL UNIQUE,
            world_id TEXT NOT NULL, identity_id TEXT NOT NULL, payload BLOB NOT NULL, payload_hash TEXT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS gift_receipt_gaps (
            sequence INTEGER PRIMARY KEY, reason TEXT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS gift_receipt_journal_state (
            id INTEGER PRIMARY KEY CHECK(id=1), source_id TEXT NOT NULL,
            head INTEGER NOT NULL, session_open INTEGER NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS store_merchant_orders (
            session_id TEXT PRIMARY KEY,world_id TEXT NOT NULL,identity_id TEXT NOT NULL,
            phase TEXT NOT NULL,take_id TEXT UNIQUE,original BLOB NOT NULL,original_sha TEXT NOT NULL)""",
        """
        CREATE UNIQUE INDEX IF NOT EXISTS active_store_seller ON store_merchant_orders(identity_id)
            WHERE phase <> 'DONE'""",
        """
        CREATE TABLE IF NOT EXISTS store_transfer_accounts (
            transfer_id TEXT PRIMARY KEY, world_id TEXT NOT NULL, identity_id TEXT NOT NULL,
            actor_id TEXT NOT NULL, chest TEXT NOT NULL, item TEXT NOT NULL, direction TEXT NOT NULL,
            moved INTEGER NOT NULL, request_id TEXT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS merchant_receipt_journal (
            sequence INTEGER PRIMARY KEY, event_id TEXT NOT NULL UNIQUE,
            world_id TEXT NOT NULL, identity_id TEXT NOT NULL, payload BLOB NOT NULL, payload_hash TEXT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS merchant_receipt_gaps (
            sequence INTEGER PRIMARY KEY, reason TEXT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS merchant_receipt_journal_state (
            id INTEGER PRIMARY KEY CHECK(id=1), source_id TEXT NOT NULL,
            head INTEGER NOT NULL, session_open INTEGER NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS player_handover_reservations (
            operation_id TEXT NOT NULL,offer_id TEXT NOT NULL,world_id TEXT NOT NULL,stage TEXT NOT NULL,
            item TEXT NOT NULL,maximum INTEGER NOT NULL,return_reserved INTEGER NOT NULL,
            source_hash TEXT NOT NULL,claim_id TEXT NOT NULL UNIQUE,
            PRIMARY KEY(operation_id,item),UNIQUE(offer_id,item))""",
        """
        CREATE TABLE IF NOT EXISTS player_item_results (
            offer_id TEXT PRIMARY KEY,world_id TEXT NOT NULL,payload BLOB NOT NULL,payload_hash TEXT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS player_item_operations (
            operation_id TEXT PRIMARY KEY,offer_id TEXT NOT NULL,world_id TEXT NOT NULL,
            terms TEXT NOT NULL,terms_hash TEXT NOT NULL,settled INTEGER NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS found_player_items (
            entity_id TEXT PRIMARY KEY,player_id TEXT NOT NULL,actor_id TEXT NOT NULL,
            character_id TEXT NOT NULL,body_id TEXT NOT NULL,world_id TEXT NOT NULL,
            chunk_x INTEGER NOT NULL,chunk_z INTEGER NOT NULL,resident_name TEXT NOT NULL,
            item TEXT NOT NULL,amount INTEGER NOT NULL CHECK(amount>0),state TEXT NOT NULL)""",
        "CREATE INDEX IF NOT EXISTS found_player_inbox ON found_player_items(player_id,state)",
        """
        CREATE TABLE IF NOT EXISTS player_item_authorizations (
            offer_id TEXT PRIMARY KEY,world_id TEXT NOT NULL,payload BLOB NOT NULL,payload_hash TEXT NOT NULL,
            state TEXT NOT NULL,evidence_id TEXT UNIQUE)""",
        """
        CREATE TABLE IF NOT EXISTS tree_replant_denials (
            parent_task TEXT PRIMARY KEY,world_id TEXT NOT NULL,identity_id TEXT NOT NULL,
            reason TEXT NOT NULL,policy TEXT NOT NULL,recorded_at TEXT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS tree_replant_steps (
            parent_task TEXT NOT NULL,world_id TEXT NOT NULL,identity_id TEXT NOT NULL,body_id TEXT NOT NULL,
            request_id TEXT PRIMARY KEY,ordinal INTEGER NOT NULL,payload BLOB NOT NULL,payload_hash TEXT NOT NULL,state TEXT NOT NULL,
            receipt BLOB,receipt_hash TEXT NOT NULL,UNIQUE(parent_task,ordinal))""",
        """
        CREATE TABLE IF NOT EXISTS tree_felling_tasks (
            task_id TEXT PRIMARY KEY,world_id TEXT NOT NULL,world_key TEXT NOT NULL,identity_id TEXT NOT NULL,
            actor_id TEXT NOT NULL,body_id TEXT NOT NULL,village_key TEXT NOT NULL,payload BLOB NOT NULL,
            state TEXT NOT NULL,core_id TEXT NOT NULL,collection_closed INTEGER NOT NULL DEFAULT 0)""",
        """
        CREATE TABLE IF NOT EXISTS tree_felling_evidence (
            observation_id INTEGER PRIMARY KEY,task_id TEXT NOT NULL,world_id TEXT NOT NULL,identity_id TEXT NOT NULL,
            core_id TEXT NOT NULL,codec TEXT NOT NULL,payload_hash TEXT NOT NULL,payload BLOB NOT NULL,
            UNIQUE(task_id,core_id,codec,payload_hash))""",
        """
        CREATE TABLE IF NOT EXISTS carried_boat_tasks (
            owner_task TEXT PRIMARY KEY,identity_id TEXT NOT NULL,actor_id TEXT NOT NULL,
            body_id TEXT NOT NULL,world_id TEXT NOT NULL,payload BLOB NOT NULL,
            state TEXT NOT NULL,root_id TEXT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS resident_event_journal (
            sequence INTEGER PRIMARY KEY, event_id TEXT NOT NULL UNIQUE,
            world_id TEXT NOT NULL, identity_id TEXT NOT NULL, payload BLOB NOT NULL, payload_hash TEXT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS resident_event_gaps (
            sequence INTEGER PRIMARY KEY, reason TEXT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS resident_event_journal_state (
            id INTEGER PRIMARY KEY CHECK(id=1), source_id TEXT NOT NULL,
            head INTEGER NOT NULL, session_open INTEGER NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS resident_player_contacts (
            identity_id TEXT NOT NULL, player_id TEXT NOT NULL, PRIMARY KEY(identity_id,player_id))""",
        """
        CREATE TABLE IF NOT EXISTS mount_attempts (
            actor_id TEXT PRIMARY KEY, identity_id TEXT NOT NULL, world_id TEXT NOT NULL,
            target_id TEXT NOT NULL, body_id TEXT NOT NULL, request_id TEXT NOT NULL,
            stopping INTEGER NOT NULL, dismounting INTEGER NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS relation_met_players (
            identity_id TEXT PRIMARY KEY, players TEXT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS craft_uses (
            craft_id TEXT PRIMARY KEY, world_id TEXT NOT NULL, identity_id TEXT NOT NULL,
            request_id TEXT NOT NULL, evidence TEXT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS craft_tasks (
            task_id TEXT PRIMARY KEY, world_id TEXT NOT NULL, identity_id TEXT NOT NULL, actor_id TEXT NOT NULL,
            owner TEXT NOT NULL, owner_task TEXT NOT NULL, context TEXT NOT NULL, payload BLOB NOT NULL, state TEXT NOT NULL, evidence TEXT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS dispositions (
            identity_id TEXT NOT NULL, disposition TEXT NOT NULL, value REAL NOT NULL, set_by TEXT NOT NULL,
            PRIMARY KEY (identity_id, disposition))""",
        """
        CREATE TABLE IF NOT EXISTS relations (
            identity_id TEXT PRIMARY KEY, friends TEXT NOT NULL, pastimes TEXT NOT NULL, set_by TEXT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS quarry_stairs (
            village_key TEXT PRIMARY KEY, first_direction INTEGER NOT NULL, stairs INTEGER NOT NULL, begun_day INTEGER NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS quarry_ores (
            village_key TEXT NOT NULL, pit_x INTEGER NOT NULL, pit_z INTEGER NOT NULL,
            x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL,
            PRIMARY KEY (village_key, pit_x, pit_z, x, y, z))""",
        """
        CREATE TABLE IF NOT EXISTS quarry_break_intents (
            village_key TEXT PRIMARY KEY, request_id TEXT NOT NULL UNIQUE, actor_id TEXT NOT NULL,
            world_id TEXT NOT NULL, pit_x INTEGER NOT NULL, pit_z INTEGER NOT NULL,
            direction INTEGER NOT NULL, next_cell INTEGER NOT NULL,
            x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL, before_block TEXT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS quarry_pickup_owed (
            village_key TEXT NOT NULL, request_id TEXT NOT NULL, actor_id TEXT NOT NULL,
            world_id TEXT NOT NULL, body_id TEXT NOT NULL, entity_id TEXT NOT NULL,
            material TEXT NOT NULL, amount INTEGER NOT NULL, pickup_id TEXT, review_reason TEXT,
            PRIMARY KEY(world_id, entity_id))""",
        // A quarry's iron branch tunnel from its stair's bottom (VillagerIronBranchStore).
        """
        CREATE TABLE IF NOT EXISTS quarry_branches (
            village_key TEXT PRIMARY KEY, pit_x INTEGER NOT NULL, pit_z INTEGER NOT NULL, direction INTEGER NOT NULL,
            next_cell INTEGER NOT NULL, ended INTEGER NOT NULL, paused_day INTEGER NOT NULL)""",
        // A village's mountain iron site, tunnel and its miner's trip (VillagerMountainTripStore).
        """
        CREATE TABLE IF NOT EXISTS mountain_trips (
            village_key TEXT PRIMARY KEY, world_id TEXT NOT NULL, site_x INTEGER, site_y INTEGER, site_z INTEGER,
            direction INTEGER, looked_day INTEGER NOT NULL, next_cell INTEGER NOT NULL, ended INTEGER NOT NULL,
            stage TEXT NOT NULL, sealed INTEGER NOT NULL, miner_id TEXT, spent TEXT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS retired_quarries (
            village_key TEXT NOT NULL, x INTEGER NOT NULL, z INTEGER NOT NULL, surface_y INTEGER NOT NULL, bottom_y INTEGER NOT NULL,
            first_direction INTEGER NOT NULL, stairs INTEGER NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS farm_plot_waits (
            plot_key TEXT PRIMARY KEY, waited_ticks INTEGER NOT NULL, dry INTEGER NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS farm_plot_frames (
            plot_key TEXT PRIMARY KEY, frame TEXT NOT NULL)""",
        // Built plots a mob took a frame block of, until each is framed again (VillagerFarmBuilding#framesDamaged).
        "CREATE TABLE IF NOT EXISTS farm_plot_reframes (plot_key TEXT PRIMARY KEY)",
        """
        CREATE TABLE IF NOT EXISTS growth_owed (
            world_id TEXT NOT NULL, x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL, span INTEGER NOT NULL,
            PRIMARY KEY (world_id, x, y, z))""",
        """
        CREATE TABLE IF NOT EXISTS planted_saplings (
            village_key TEXT NOT NULL, world_id TEXT NOT NULL, x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL,
            PRIMARY KEY (world_id, x, y, z))""",
        """
        CREATE TABLE IF NOT EXISTS cooking_batches (
            batch_id TEXT PRIMARY KEY, actor_id TEXT NOT NULL, identity_id TEXT NOT NULL, body_id TEXT NOT NULL,
            world_id TEXT NOT NULL, world_key TEXT NOT NULL, village_key TEXT NOT NULL,
            x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL,
            storage_x INTEGER NOT NULL, storage_y INTEGER NOT NULL, storage_z INTEGER NOT NULL,
            raw_item TEXT NOT NULL, cooked_item TEXT NOT NULL, requested INTEGER NOT NULL CHECK(requested BETWEEN 1 AND 8),
            phase TEXT NOT NULL CHECK(phase IN ('ACTIVE','REVIEW','DONE','CANCELLED')), stop_input INTEGER NOT NULL DEFAULT 0 CHECK(stop_input IN (0,1)))""",
        "CREATE UNIQUE INDEX IF NOT EXISTS cooking_station_owner ON cooking_batches(world_id,x,y,z) WHERE phase IN ('ACTIVE','REVIEW')",
        "CREATE UNIQUE INDEX IF NOT EXISTS cooking_actor_owner ON cooking_batches(actor_id) WHERE phase IN ('ACTIVE','REVIEW')",
        """
        CREATE TABLE IF NOT EXISTS directed_smelts (
            batch_id TEXT PRIMARY KEY, actor_id TEXT NOT NULL, identity_id TEXT NOT NULL, body_id TEXT NOT NULL,
            world_id TEXT NOT NULL, world_key TEXT NOT NULL, village_key TEXT NOT NULL,
            x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL,
            storage_x INTEGER, storage_y INTEGER, storage_z INTEGER,
            raw_item TEXT NOT NULL, cooked_item TEXT NOT NULL, requested INTEGER NOT NULL CHECK(requested BETWEEN 1 AND 64),
            phase TEXT NOT NULL CHECK(phase IN ('ACTIVE','REVIEW','DONE','CANCELLED')), stop_input INTEGER NOT NULL DEFAULT 0,
            destination TEXT NOT NULL, purpose TEXT NOT NULL, recipe_key TEXT NOT NULL)""",
        "CREATE UNIQUE INDEX IF NOT EXISTS smelt_station_owner ON directed_smelts(world_id,x,y,z) WHERE phase IN ('ACTIVE','REVIEW')",
        "CREATE UNIQUE INDEX IF NOT EXISTS smelt_actor_owner ON directed_smelts(actor_id) WHERE phase IN ('ACTIVE','REVIEW')",
        """
        CREATE TABLE IF NOT EXISTS smelt_reviews (
            batch_id TEXT PRIMARY KEY, since_ms INTEGER NOT NULL, retired_ms INTEGER, detail TEXT, cleared_ms INTEGER)""",
        """
        CREATE TABLE IF NOT EXISTS smelt_recipients (
            batch_id TEXT PRIMARY KEY, world_id TEXT NOT NULL, receiver_actor TEXT NOT NULL,
            receiver_character TEXT NOT NULL, receiver_body TEXT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS smelt_deliveries (
            batch_id TEXT NOT NULL, world_id TEXT NOT NULL, delivery_key TEXT PRIMARY KEY, operation_id TEXT UNIQUE NOT NULL,
            original_output TEXT NOT NULL, source_index INTEGER NOT NULL, component_sha TEXT NOT NULL, amount INTEGER NOT NULL,
            giver_checkpoint INTEGER NOT NULL, receiver_checkpoint INTEGER NOT NULL, completed_at TEXT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS cooking_movements (
            batch_id TEXT NOT NULL, world_id TEXT NOT NULL, movement_key TEXT PRIMARY KEY,
            role TEXT NOT NULL, item TEXT NOT NULL, amount INTEGER NOT NULL, required_sha TEXT, input_operation TEXT,
            operation_id TEXT UNIQUE, disposition TEXT, evidence BLOB)""",
        """
        CREATE TABLE IF NOT EXISTS sapling_growth_sources (
            request_id TEXT PRIMARY KEY, world_id TEXT NOT NULL, village_key TEXT, x INTEGER, y INTEGER, z INTEGER,
            block_key TEXT, placed_second INTEGER, placed_nano INTEGER, active INTEGER NOT NULL DEFAULT 0)""",
        "CREATE INDEX IF NOT EXISTS sapling_growth_cell ON sapling_growth_sources(world_id,x,y,z,placed_second,placed_nano)",
        """
        CREATE TABLE IF NOT EXISTS farm_frame_waits (
            village_key TEXT PRIMARY KEY, frame TEXT NOT NULL, plot_x INTEGER, plot_z INTEGER)""",
        """
        CREATE TABLE IF NOT EXISTS ground_damage (
            village_key TEXT NOT NULL, world_id TEXT NOT NULL, x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL,
            block_data TEXT NOT NULL, PRIMARY KEY (village_key, x, y, z))""",
        // Legacy ground_damage can contain old pits and untyped explosions. It is never copied
        // into the positive journal. New rows have an expiring work item and a witnessed mob cause.
        MOB_GROUND_DAMAGE,
        MOB_GROUND_DAMAGE_INDEX,
        """
        CREATE TABLE IF NOT EXISTS player_ground_edits (
            world_id TEXT NOT NULL, x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL,
            PRIMARY KEY (world_id, x, y, z))""",
        // Witnessed damage to a village's recorded plan that is not yet put back (VillagerPlanDamageStore;
        // "All the village built": house, door and path damage is kept across restarts).
        """
        CREATE TABLE IF NOT EXISTS plan_damage (
            village_key TEXT NOT NULL, world_id TEXT NOT NULL, x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL,
            original_block_data TEXT NOT NULL, PRIMARY KEY (village_key, x, y, z))""",
        """
        CREATE TABLE IF NOT EXISTS village_names (
            village_key TEXT PRIMARY KEY, name TEXT NOT NULL, set_by TEXT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS village_name_beds (
            village_key TEXT NOT NULL, bed_slot_key TEXT NOT NULL, PRIMARY KEY (village_key, bed_slot_key))""",
        """
        CREATE TABLE IF NOT EXISTS trader_trips (
            identity_id TEXT PRIMARY KEY, visit_id TEXT NOT NULL, actor_id TEXT NOT NULL, home_village TEXT NOT NULL,
            host_village TEXT NOT NULL, phase TEXT NOT NULL, transit_id TEXT, carried TEXT NOT NULL, wanted TEXT NOT NULL,
            stand_in INTEGER NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS trader_trip_before (
            identity_id TEXT PRIMARY KEY, held TEXT NOT NULL)""",
        "CREATE TABLE IF NOT EXISTS trader_trip_relief (identity_id TEXT PRIMARY KEY)",
        """
        CREATE TABLE IF NOT EXISTS trader_trip_loading (
            identity_id TEXT NOT NULL, queue_index INTEGER NOT NULL, step_id TEXT NOT NULL,
            world_id TEXT NOT NULL, x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL,
            item TEXT NOT NULL, amount INTEGER NOT NULL, PRIMARY KEY (identity_id, queue_index))""",
        """
        CREATE TABLE IF NOT EXISTS death_places (
            world_id TEXT NOT NULL, x REAL NOT NULL, y REAL NOT NULL, z REAL NOT NULL, until_full_time INTEGER NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS trader_days (
            identity_id TEXT PRIMARY KEY, last_day INTEGER NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS relief_set_out (
            village_key TEXT PRIMARY KEY, game_time INTEGER NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS relief_sent_from (
            village_key TEXT PRIMARY KEY, game_time INTEGER NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS held_errands (
            village_key TEXT NOT NULL, errand TEXT NOT NULL, world_id TEXT NOT NULL, x REAL NOT NULL, y REAL NOT NULL, z REAL NOT NULL,
            who TEXT NOT NULL, until_full_time INTEGER NOT NULL, PRIMARY KEY (village_key, errand))""",
        """
        CREATE TABLE IF NOT EXISTS garden_plans (
            village_key TEXT PRIMARY KEY, body TEXT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS dirt_pits (
            village_key TEXT NOT NULL, number INTEGER NOT NULL, world_id TEXT NOT NULL, x INTEGER NOT NULL, z INTEGER NOT NULL,
            surface_y INTEGER NOT NULL, next_cell INTEGER NOT NULL, layer_dug INTEGER NOT NULL, spent INTEGER NOT NULL,
            PRIMARY KEY (village_key, number))""",
        // A pit topped by sand where its village has no dirt ground (2026-11-14); a pit with no row here is a dirt pit.
        """
        CREATE TABLE IF NOT EXISTS dirt_pit_tops (
            village_key TEXT NOT NULL, number INTEGER NOT NULL, top TEXT NOT NULL, PRIMARY KEY (village_key, number))""",
        """
        CREATE TABLE IF NOT EXISTS saved_trees (
            village_key TEXT NOT NULL, world_id TEXT NOT NULL, x INTEGER NOT NULL,
            base_y INTEGER NOT NULL, z INTEGER NOT NULL, kind TEXT NOT NULL, height INTEGER NOT NULL,
            stand_x INTEGER NOT NULL, stand_z INTEGER NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS farm_water_places (
            village_key TEXT PRIMARY KEY, state TEXT NOT NULL, min_x INTEGER NOT NULL, min_z INTEGER NOT NULL,
            level INTEGER NOT NULL, size TEXT NOT NULL, cost INTEGER NOT NULL, since_full_time INTEGER NOT NULL)""",
        // Beds that still stand but are no home, which still join their village's beds (VillagerStandingBeds).
        """
        CREATE TABLE IF NOT EXISTS standing_beds (owner_key TEXT PRIMARY KEY, world_id TEXT NOT NULL)""",
        // Every barricade block a resident placed in a door and none has broken (VillagerBarricadeLedger).
        """
        CREATE TABLE IF NOT EXISTS barricade_cells (
            world_id TEXT NOT NULL, x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL, block TEXT NOT NULL,
            PRIMARY KEY (world_id, x, y, z))""",
        // Which village each bed belongs to, kept so a village's key stays as beds join or leave (VillagerVillageKeys).
        """
        CREATE TABLE IF NOT EXISTS village_keys (
            bed_slot_key TEXT PRIMARY KEY, village_key TEXT NOT NULL)""",
        // Whom a character likes and dislikes (API 3.8): one row a person, kind one of liked_resident, disliked_resident,
        // liked_player, disliked_player.
        """
        CREATE TABLE IF NOT EXISTS relation_standing (
            identity_id TEXT NOT NULL, kind TEXT NOT NULL, other_id TEXT NOT NULL, PRIMARY KEY (identity_id, kind, other_id))""",
        // Observed own-craft proof and unresolved pre-submit intents; never a substitute for actual bedding stock.
        """
        CREATE TABLE IF NOT EXISTS guest_bed_crafts (
            identity_id TEXT PRIMARY KEY, world_id TEXT NOT NULL, actor_id TEXT NOT NULL, intent_id TEXT NOT NULL UNIQUE,
            craft_id TEXT UNIQUE, recipe TEXT NOT NULL, crafts INTEGER NOT NULL, state TEXT NOT NULL,
            first_straw_craft TEXT UNIQUE, own_evidence TEXT NOT NULL, evidence TEXT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS personal_storage_moves (
            id TEXT PRIMARY KEY,placement_id TEXT NOT NULL,identity_id TEXT NOT NULL,body_id TEXT NOT NULL,
            world_id TEXT NOT NULL,direction TEXT NOT NULL,item TEXT NOT NULL,amount INTEGER NOT NULL,
            state TEXT NOT NULL,moved INTEGER NOT NULL)""",
        "CREATE UNIQUE INDEX IF NOT EXISTS personal_storage_open ON personal_storage_moves(identity_id) WHERE state IN ('OPEN','REVIEW')",
        """
        CREATE TABLE IF NOT EXISTS personal_storage_observations (
            placement_id TEXT PRIMARY KEY,identity_id TEXT NOT NULL,world_id TEXT NOT NULL,
            observed_at TEXT NOT NULL,contents BLOB NOT NULL,contents_hash TEXT NOT NULL)""",
        // Character-owned physical storage, separate from village stock and carried goods.
        """
        CREATE TABLE IF NOT EXISTS personal_storage (
            identity_id TEXT NOT NULL,actor_id TEXT NOT NULL,body_id TEXT NOT NULL,
            world_id TEXT NOT NULL,world_key TEXT NOT NULL,bed_x INTEGER NOT NULL,bed_y INTEGER NOT NULL,bed_z INTEGER NOT NULL,
            x INTEGER NOT NULL,y INTEGER NOT NULL,z INTEGER NOT NULL,placement_id TEXT PRIMARY KEY,state TEXT NOT NULL,
            UNIQUE(world_id,x,y,z))""",
        // Native guest-bedding custody; explicitly separate from permanent homes/population slots.
        """
        CREATE TABLE IF NOT EXISTS guest_beds (
            identity_id TEXT PRIMARY KEY, world_id TEXT NOT NULL, x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL,
            facing TEXT NOT NULL, request_id TEXT NOT NULL, committed INTEGER NOT NULL,
            UNIQUE(world_id,x,y,z))""",
        // Physical farmer-pen reservations, never animal creation, population homes or inventory credit.
        """
        CREATE TABLE IF NOT EXISTS pen_stocking (
            pen_id TEXT PRIMARY KEY, world_id TEXT NOT NULL, village_key TEXT NOT NULL,
            actor_id TEXT NOT NULL UNIQUE, identity_id TEXT NOT NULL, animal_id TEXT NOT NULL UNIQUE,
            stage TEXT NOT NULL, pending_family TEXT NOT NULL DEFAULT '', pending_intent TEXT NOT NULL DEFAULT '',
            pending_request TEXT NOT NULL DEFAULT '', pending_since INTEGER NOT NULL DEFAULT 0,
            stopping INTEGER NOT NULL DEFAULT 0, started_at INTEGER NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS animal_pens (
            id TEXT PRIMARY KEY, village_key TEXT NOT NULL, world_id TEXT NOT NULL, animal_key TEXT NOT NULL,
            min_x INTEGER NOT NULL, feet_y INTEGER NOT NULL, min_z INTEGER NOT NULL,
            fence_key TEXT NOT NULL, gate_key TEXT NOT NULL, built INTEGER NOT NULL,
            pending_id TEXT NOT NULL, pending_actor TEXT NOT NULL, pending_identity TEXT NOT NULL, submitted_at INTEGER NOT NULL,
            UNIQUE(world_id,min_x,min_z))""",
        // Used physical return receipts: pending ordinary gives and completed audited return credits.
        """
        CREATE TABLE IF NOT EXISTS obligation_returns (
            id TEXT PRIMARY KEY, identity_id TEXT NOT NULL, world_id TEXT NOT NULL, player_id TEXT NOT NULL,
            item TEXT NOT NULL, amount INTEGER NOT NULL, outgoing_id TEXT NOT NULL, incoming_id TEXT,
            source_row TEXT NOT NULL, source_request TEXT NOT NULL, state TEXT NOT NULL, evidence TEXT NOT NULL,
            at_millis INTEGER NOT NULL, UNIQUE(outgoing_id, item), UNIQUE(incoming_id, item))""",
        // What a character owes a player, or its village's store (player_id empty), one row a line (VillagerObligations):
        // state PENDING_IN, OWED or PENDING_OUT, tied to Core's exchange while one moves the goods.
        """
        CREATE TABLE IF NOT EXISTS obligations (
            id TEXT PRIMARY KEY, identity_id TEXT NOT NULL, player_id TEXT NOT NULL, item TEXT NOT NULL, amount INTEGER NOT NULL,
            state TEXT NOT NULL, exchange_id TEXT NOT NULL, request_id TEXT NOT NULL, purpose TEXT NOT NULL, chest TEXT NOT NULL,
            hire_from INTEGER NOT NULL, hire_to INTEGER NOT NULL, served_until INTEGER NOT NULL, ended_unserved INTEGER NOT NULL)"""
    );

    /** A read of the database. */
    @FunctionalInterface
    public interface Read<T> {
        /**
         * Reads through the connection.
         *
         * @param connection the open connection; not to be kept
         * @return what was read
         * @throws SQLException on a failed statement
         * @throws IOException when a row cannot be understood
         */
        T run(Connection connection) throws SQLException, IOException;
    }

    /** A change to the database, all of it or none. */
    @FunctionalInterface
    public interface Write {
        /**
         * Changes rows through the connection.
         *
         * @param connection the open connection; not to be kept
         * @throws SQLException on a failed statement
         * @throws IOException to roll the change back
         */
        void run(Connection connection) throws SQLException, IOException;
    }

    private final Path file;
    private final Connection connection;
    private boolean inTransaction;

    VillagerDatabase(final Connection connection,final Path file) {
        this.file=file.toAbsolutePath();
        this.connection = connection;
    }

    /**
     * Opens the database, creating it and its tables when it does not exist yet.
     *
     * @param file the database file
     * @return the open database
     * @throws IOException when the driver is missing, the file cannot be opened, or it holds a
     *     schema this build does not know
     */
    public static VillagerDatabase open(final Path file) throws IOException {
        Objects.requireNonNull(file, "file");
        Files.createDirectories(file.toAbsolutePath().getParent());
        final Connection connection;
        try {
            Class.forName("org.sqlite.JDBC");
            connection = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
        } catch (ClassNotFoundException | SQLException failure) {
            throw new IOException("Could not open " + file.getFileName() + ": " + failure.getMessage(), failure);
        }
        final VillagerDatabase database = new VillagerDatabase(connection,file);
        try {
            database.prepare();
            VillageJournalStorage.recover(database);
        } catch (IOException | SQLException failure) {
            database.close();
            throw failure instanceof IOException refused ? refused
                : new IOException("Could not prepare " + file.getFileName() + ": " + failure.getMessage(), failure);
        }
        return database;
    }

    Path file() {
        return this.file;
    }

    private void prepare() throws IOException, SQLException {
        final int version;
        try (Statement statement = this.connection.createStatement()) {
            statement.execute("PRAGMA journal_mode=WAL");
            statement.execute("PRAGMA synchronous=NORMAL");
            try (ResultSet row = statement.executeQuery("PRAGMA user_version")) {
                version = row.next() ? row.getInt(1) : 0;
            }
        }
        if (version != 0 && version != SCHEMA_VERSION) {
            throw new IOException("Unsupported database schema version: " + version);
        }
        this.write(connection -> {
            try (Statement statement = connection.createStatement()) {
                if (version == 0) {
                    for (String table : SCHEMA) {
                        statement.execute(table);
                    }
                    statement.execute("PRAGMA user_version=" + SCHEMA_VERSION);
                }
                final boolean classifyOldSaplings;
                try (ResultSet rows = statement.executeQuery(
                    "SELECT 1 FROM sqlite_master WHERE type='table' AND name='sapling_growth_sources'")) {
                    classifyOldSaplings = !rows.next();
                }
                for (String table : VILLAGE_PUBLICATION_SCHEMA) {
                    statement.execute(table);
                }
                for (String table : ADDITIVE) {
                    statement.execute(table);
                }
                final boolean hasFrameOrigin;
                try (ResultSet columns = statement.executeQuery(
                    "SELECT 1 FROM pragma_table_info('farm_frame_waits') WHERE name='plot_x'")) {
                    hasFrameOrigin = columns.next();
                }
                if (!hasFrameOrigin) {
                    statement.execute("ALTER TABLE farm_frame_waits ADD COLUMN plot_x INTEGER");
                    statement.execute("ALTER TABLE farm_frame_waits ADD COLUMN plot_z INTEGER");
                }
                final boolean hasRepairFailureTick;
                try (ResultSet columns = statement.executeQuery(
                    "SELECT 1 FROM pragma_table_info('mob_ground_damage') WHERE name='approach_failed_tick'")) {
                    hasRepairFailureTick = columns.next();
                }
                if (!hasRepairFailureTick) {
                    statement.execute("ALTER TABLE mob_ground_damage ADD COLUMN approach_failed_tick INTEGER NOT NULL DEFAULT -1");
                }
                final boolean hasRepairFailures;
                try (ResultSet columns = statement.executeQuery(
                    "SELECT 1 FROM pragma_table_info('mob_ground_damage') WHERE name='approach_failures'")) {
                    hasRepairFailures = columns.next();
                }
                if (!hasRepairFailures) {
                    statement.execute("ALTER TABLE mob_ground_damage ADD COLUMN approach_failures INTEGER NOT NULL DEFAULT 0");
                }
                final boolean takesAnyExplosion;
                try (ResultSet rows = statement.executeQuery(
                    "SELECT 1 FROM sqlite_master WHERE type='table' AND name='mob_ground_damage' AND sql LIKE '%''EXPLOSION''%'")) {
                    takesAnyExplosion = rows.next();
                }
                if (!takesAnyExplosion) {
                    // Every destructive explosion is now repaired, not only a creeper's ("if someone just
                    // blows up a village then they can rebuild it"); SQLite cannot widen a CHECK, so the table is rebuilt.
                    final String columns = "village_key, world_id, x, y, z, original_block_data, cause, approach_failed_tick, approach_failures";
                    statement.execute("ALTER TABLE mob_ground_damage RENAME TO mob_ground_damage_before_explosions");
                    statement.execute(MOB_GROUND_DAMAGE);
                    statement.execute("INSERT INTO mob_ground_damage (" + columns + ") SELECT " + columns
                        + " FROM mob_ground_damage_before_explosions");
                    statement.execute("DROP TABLE mob_ground_damage_before_explosions");
                    statement.execute(MOB_GROUND_DAMAGE_INDEX);
                }
                final boolean hasReleasedLead;
                try (ResultSet columns = statement.executeQuery(
                    "SELECT 1 FROM pragma_table_info('pen_stocking') WHERE name='released_lead'")) {
                    hasReleasedLead = columns.next();
                }
                if (!hasReleasedLead) {
                    statement.execute("ALTER TABLE pen_stocking ADD COLUMN released_lead TEXT");
                }
                final boolean hasClosedCollection;
                try (ResultSet columns = statement.executeQuery(
                    "SELECT 1 FROM pragma_table_info('tree_felling_tasks') WHERE name='collection_closed'")) {
                    hasClosedCollection = columns.next();
                }
                if (!hasClosedCollection) {
                    statement.execute("ALTER TABLE tree_felling_tasks ADD COLUMN collection_closed INTEGER NOT NULL DEFAULT 0");
                }
                if (classifyOldSaplings) {
                    // On first upgrade, only previously active village/cell rows may adopt an old completed receipt.
                    // Future completions are independent originals, even if the server stops before the growth callback.
                    statement.executeUpdate("INSERT INTO sapling_growth_sources(request_id,world_id) "
                        + "SELECT request_id,world_id FROM tree_replant_steps WHERE state='COMPLETED'");
                }
            }
        });
    }

    /**
     * Reads the database.
     *
     * @param read the read
     * @param <T> what it returns
     * @return what was read
     * @throws IOException when a statement fails or a row cannot be understood
     */
    public <T> T read(final Read<T> read) throws IOException {
        try {
            return read.run(this.connection);
        } catch (SQLException failure) {
            throw new IOException("Database read failed: " + failure.getMessage(), failure);
        }
    }

    /**
     * Reads the schema version the file carries, on the runtime's own connection: the shortest proof that it still answers.
     *
     * @return the version
     * @throws IOException when the database cannot be read
     */
    public int schemaVersion() throws IOException {
        return this.read(connection -> {
            try (var statement = connection.createStatement(); var row = statement.executeQuery("PRAGMA user_version")) {
                return row.next() ? row.getInt(1) : 0;
            }
        });
    }

    /**
     * Captures a consistent read-only view on a separate connection, including committed WAL rows.
     * Does not share the runtime writer's connection or checkpoint/copy its live files.
     * @param read bounded immutable snapshot projection
     * @param <T> captured value type
     * @return captured value
     * @throws IOException if a committed snapshot cannot be read
     */
    public <T> T snapshot(final Read<T> read) throws IOException {
        try(var snapshot=DriverManager.getConnection("jdbc:sqlite:"+this.file.toUri()+"?mode=ro")) {
            snapshot.setAutoCommit(false);
            try {return read.run(snapshot);}finally{snapshot.rollback();}
        }catch(SQLException failure){throw new IOException("Read-only database snapshot failed: "+failure.getMessage(),failure);}
    }

    /**
     * Changes the database in one transaction, or joins the transaction already open.
     *
     * @param write the change
     * @throws IOException when it fails; the whole transaction has then been rolled back
     */
    public void write(final Write write) throws IOException {
        if (this.inTransaction) {
            try {
                write.run(this.connection);
            } catch (SQLException failure) {
                throw new IOException("Database write failed: " + failure.getMessage(), failure);
            }
            return;
        }
        try {
            this.connection.setAutoCommit(false);
            this.inTransaction = true;
            write.run(this.connection);
            this.connection.commit();
        } catch (SQLException | IOException | RuntimeException failure) {
            this.rollBack(failure);
            throw failure instanceof IOException refused ? refused
                : new IOException("Database write failed: " + failure.getMessage(), failure);
        } finally {
            this.inTransaction = false;
            try {
                this.connection.setAutoCommit(true);
            } catch (SQLException ignored) {
                // The connection is broken; the next statement reports it.
            }
        }
    }

    /**
     * Persists an intent before an external physical effect. A NORMAL outer transaction cannot
     * supply this boundary, so nesting is refused before any callback or effect is permitted.
     */
    public void writeDurable(final Write change) throws IOException {
        if (this.inTransaction) { throw new IOException("A durable intent cannot join an outer transaction."); }
        IOException failed=null;
        try {
            try (Statement statement=this.connection.createStatement()) { statement.execute("PRAGMA synchronous=FULL"); }
            this.write(change);
        } catch (SQLException failure) {
            failed=new IOException("Durable database write failed: "+failure.getMessage(),failure);
            throw failed;
        } catch (IOException failure) {
            failed=failure;throw failure;
        } finally {
            try (Statement statement=this.connection.createStatement()) { statement.execute("PRAGMA synchronous=NORMAL"); }
            catch (SQLException failure) {
                if (failed!=null) { failed.addSuppressed(failure); }
                else { throw new IOException("Could not restore database durability mode.",failure); }
            }
        }
    }

    private void rollBack(final Exception cause) {
        try {
            this.connection.rollback();
        } catch (SQLException failure) {
            cause.addSuppressed(failure);
        }
    }

    /**
     * Reads a value kept in the database itself.
     *
     * @param name its name
     * @return the value, or empty when none is kept
     * @throws IOException when the read fails
     */
    public Optional<String> meta(final String name) throws IOException {
        return this.read(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("SELECT value FROM meta WHERE name = ?")) {
                statement.setString(1, name);
                try (ResultSet row = statement.executeQuery()) {
                    return row.next() ? Optional.of(row.getString(1)) : Optional.empty();
                }
            }
        });
    }

    /**
     * Keeps a value in the database itself.
     *
     * @param name its name
     * @param value the value
     * @throws IOException when the write fails
     */
    public void meta(final String name, final String value) throws IOException {
        this.write(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO meta (name, value) VALUES (?, ?) ON CONFLICT (name) DO UPDATE SET value = excluded.value")) {
                statement.setString(1, name);
                statement.setString(2, value);
                statement.executeUpdate();
            }
        });
    }

    /** Closes the connection; later use fails with an {@link IOException}. */
    @Override
    public void close() {
        try {
            this.connection.close();
        } catch (SQLException ignored) {
            // Closing at disable: nothing more can be done, and SQLite recovers its WAL at next open.
        }
    }
}
