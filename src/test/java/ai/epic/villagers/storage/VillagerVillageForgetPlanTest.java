package ai.epic.villagers.storage;

import static org.junit.jupiter.api.Assertions.*;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Exact offline deletion candidates/protected accounting only; no executor or native effects exist. */
final class VillagerVillageForgetPlanTest {
    @TempDir Path directory;
    VillagerDatabase open()throws IOException{return VillagerDatabase.open(directory.resolve("villagers.db"));}
    void seed(VillagerDatabase db)throws Exception {
        db.write(c->{try(var s=c.createStatement()) {
            s.execute("INSERT INTO village_keys VALUES('bed-a','village-a'),('bed-b','village-ab')");
            s.execute("INSERT INTO residents VALUES('bed-a','char-a','world',1,64,1,'farmer','female','STANDARD','Ada',1),('bed-b','char-b','world',2,64,1,'farmer','male','STANDARD','Ben',2)");
            s.execute("INSERT INTO farm_plots VALUES('village-a',1,2,63,'SMALL','wheat',0),('village-ab',3,4,63,'SMALL','wheat',0)");
            s.execute("INSERT INTO farm_plot_waits VALUES('village-a|1,2',99,0),('village-ab|3,4',88,0)");
            s.execute("INSERT INTO village_plans VALUES('village-a',X'001122FF')");
            s.execute("INSERT INTO obligations VALUES('debt-a','char-a','player-a','minecraft:emerald',3,'OWED','','request-a','PRICE','',0,0,0,0)");
        }});
    }
    @Test void candidateRowsAreExactAndNeverIncludeIdentityDebtHistoryOrForeignKeyPrefix()throws Exception {
        try(var db=open()) {
            seed(db);var plan=new VillagerVillageForgetPlan(db).capture("village-a");
            assertEquals(3,plan.candidates().size());assertEquals(Set.of("farm_plots","farm_plot_waits","village_plans"),plan.candidates().stream().map(VillagerVillageForgetPlan.Row::table).collect(java.util.stream.Collectors.toSet()));
            assertEquals(3,plan.protectedRows().size());assertTrue(plan.protectedRows().stream().anyMatch(row->row.table().equals("obligations")));
            assertTrue(plan.retainedTables().containsAll(Set.of("residents","obligations","obligation_returns","player_item_authorizations","village_event_journal","tree_felling_tasks")));
            long rows=db.read(c->{try(var s=c.createStatement();var r=s.executeQuery("SELECT count(*) FROM farm_plots")){r.next();return r.getLong(1);}});assertEquals(2,rows,"planning never deletes anything");
        }
    }
    @Test void fullOriginalManifestSurvivesRestartAndRejectsWrongOperatorKeyOrChangedRows()throws Exception {
        VillagerVillageForgetPlan.Plan first;
        try(var db=open()){seed(db);first=new VillagerVillageForgetPlan(db).capture("village-a");}
        try(var db=open()) {
            var planner=new VillagerVillageForgetPlan(db);var restarted=planner.capture("village-a");assertEquals(first,restarted);
            assertTrue(restarted.confirms("village-a",first.sha256()));assertFalse(restarted.confirms("village-ab",first.sha256()));assertFalse(restarted.confirms("village-a","changed"));
            db.write(c->{try(var s=c.createStatement()){s.execute("UPDATE village_plans SET plan=X'001122FE' WHERE village_key='village-a'");}});
            var changed=planner.capture("village-a");assertEquals(first.candidates().size(),changed.candidates().size());assertNotEquals(first.sha256(),changed.sha256(),"same counts are not the same original rows");
        }
    }
    @Test void protectedDebtChangesInvalidateManifestAndForeignRowsRemainOutsideItsSelection()throws Exception {
        try(var db=open()) {
            seed(db);var planner=new VillagerVillageForgetPlan(db);var first=planner.capture("village-a");
            db.write(c->{try(var s=c.createStatement()){s.execute("UPDATE farm_plots SET built=1 WHERE village_key='village-ab'");}});
            assertEquals(first,planner.capture("village-a"));
            db.write(c->{try(var s=c.createStatement()){s.execute("UPDATE obligations SET amount=4 WHERE id='debt-a'");}});
            assertNotEquals(first.sha256(),planner.capture("village-a").sha256());
            assertThrows(IOException.class,()->planner.capture("' OR 1=1 --"),"operator key is always a bound literal; unknown is never permission");
            var protectedBefore=planner.capture("village-a");
            db.write(c->{try(var s=c.createStatement()){s.execute("INSERT INTO village_keys VALUES('new-bed','village-a')");}});
            assertNotEquals(protectedBefore.sha256(),planner.capture("village-a").sha256(),"new membership invalidates the same deletion preview even before a resident is recorded");
        }
    }
    @Test void missingOrOversizedEvidenceFailsWithoutEmptyFallbackOrMutation()throws Exception {
        try(var db=open()) {
            seed(db);var planner=new VillagerVillageForgetPlan(db);
            db.write(c->{try(var s=c.prepareStatement("UPDATE village_plans SET plan=? WHERE village_key='village-a'")){s.setBytes(1,new byte[1_048_577]);s.executeUpdate();}});
            assertThrows(IOException.class,()->planner.capture("village-a"));
            db.write(c->{try(var s=c.createStatement()){s.execute("DROP TABLE farm_plot_waits");}});
            assertThrows(IOException.class,()->planner.capture("village-a"));
            long debt=db.read(c->{try(var s=c.createStatement();var r=s.executeQuery("SELECT amount FROM obligations WHERE id='debt-a'")){r.next();return r.getLong(1);}});assertEquals(3,debt);
        }
    }
}
