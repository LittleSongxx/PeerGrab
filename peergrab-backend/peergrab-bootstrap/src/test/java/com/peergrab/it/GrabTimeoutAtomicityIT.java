package com.peergrab.it;

import com.peergrab.core.model.errand.ErrandType;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.core.service.trade.GrabTransactionalStep;
import com.peergrab.core.service.trade.PublishErrandService;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties="peergrab.credit.max-ongoing=10000")
@EnabledIfSystemProperty(named="peergrab.it",matches="true")
class GrabTimeoutAtomicityIT {
    @Autowired PublishErrandService publish;
    @Autowired GrabTransactionalStep grab;
    @Autowired ErrandRepository errands;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager manager;
    @Autowired SnowflakeIdGenerator ids;
    @BeforeAll static void middleware(){MiddlewareAvailable.require();}

    @Test void committedGrabAlreadyHasTimeoutWithoutAnyPostCommitCallback() {
        long id=create();
        lock(id);
        assertEquals("LOCKED",jdbc.queryForObject("SELECT status FROM errand WHERE id=?",String.class,id));
        assertEquals(1,count(id));
    }

    @Test void rollingBackGrabAlsoRollsBackTimeoutRegistration() {
        long id=create();
        new TransactionTemplate(manager).executeWithoutResult(status->{
            lock(id);
            assertEquals(1,count(id));
            status.setRollbackOnly();
        });
        assertEquals("PUBLISHED",jdbc.queryForObject("SELECT status FROM errand WHERE id=?",String.class,id));
        assertEquals(0,count(id));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM grab_record WHERE errand_id=?",Integer.class,id));
    }
    private long create(){
        return publish.publish(new PublishErrandService.Command(1,1001,ErrandType.DELIVERY,
                "atomic-timeout",800,1)).errandId();
    }
    private void lock(long id){
        var task=errands.findById(id).orElseThrow();
        assertEquals(GrabTransactionalStep.LockResult.GRABBED,grab.lockAndRecord(1,id,2001,
                task.version(),1,task.round(),ids.nextId(),ErrandStatus.PUBLISHED,"atomic-"+id));
    }
    private int count(long id){
        return jdbc.queryForObject("SELECT COUNT(*) FROM local_message WHERE msg_key LIKE ?",
                Integer.class,"%"+id+"%");
    }
}
