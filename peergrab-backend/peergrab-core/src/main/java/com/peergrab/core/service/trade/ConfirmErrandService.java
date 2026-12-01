package com.peergrab.core.service.trade;

import com.peergrab.core.integration.grab.CandidateQueue;
import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.springframework.stereotype.Service;

import java.util.Objects;

/** Accept a task only within its database confirmation window. */
@Service
public class ConfirmErrandService {
    private final ErrandRepository errands;
    private final ErrandStatusUpdates updates;
    private final CandidateQueue candidates;

    public ConfirmErrandService(ErrandRepository errands, ErrandStatusUpdates updates, CandidateQueue candidates) {
        this.errands = errands;
        this.updates = updates;
        this.candidates = candidates;
    }

    public record Command(long errandId, long runnerId) {}

    public void confirm(Command cmd) {
        updates.apply(() -> accept(cmd), errand -> candidates.clearAfterConfirm(errand.id()));
    }

    private Errand accept(Command cmd) {
        Errand errand = errands.findForConfirmation(cmd.errandId())
                .orElseThrow(() -> new BizException(ErrorCode.ERRAND_NOT_FOUND, "id=" + cmd.errandId()));
        if (errand.status() == ErrandStatus.ACCEPTED) {
            if (Objects.equals(errand.grabberId(), cmd.runnerId())) return null;
            throw new BizException(ErrorCode.NOT_CURRENT_GRABBER, "actor=" + cmd.runnerId());
        }
        long version = errand.version();
        errand.acceptByRunner(cmd.runnerId(), version);
        if (errands.casAccept(errand.id(), cmd.runnerId(), version) == 0) {
            if (errands.confirmTimeoutDue(errand.id(), errand.round())) {
                throw new BizException(ErrorCode.CONFIRM_DEADLINE_EXPIRED, "id=" + errand.id());
            }
            throw new BizException(ErrorCode.STALE_VERSION, "确认失败，任务状态已变更 id=" + errand.id());
        }
        errands.appendStatusLog(errand.id(), ErrandStatus.LOCKED, ErrandStatus.ACCEPTED,
                errand.round(), cmd.runnerId());
        candidates.clearInConfirmation(errand.id());
        return errand;
    }
}
