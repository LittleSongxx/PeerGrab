package com.peergrab.worker;

import com.peergrab.core.model.wallet.AccountType;
import com.peergrab.core.repository.wallet.AccountArchiveRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

/** 账户归档 job：候选批次、关闭开关、失败隔离。 */
class AccountArchiveJobTest {

    private final AccountArchiveRepository repository = mock(AccountArchiveRepository.class);

    private static TransactionOperations directTransaction() {
        return new TransactionOperations() {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                return action.doInTransaction(new SimpleTransactionStatus());
            }
        };
    }

    @Test
    @DisplayName("按批次归档，尾批不足批次大小时结束")
    void archivesInBatches() {
        var first = List.of(
                new AccountArchiveRepository.ArchivedAccount(11L, 1L, AccountType.ESCROW, 0, 0, 3, Instant.now()),
                new AccountArchiveRepository.ArchivedAccount(12L, 1L, AccountType.COMMISSION, 0, 0, 1, Instant.now()));
        when(repository.lockArchiveCandidates(90, 2)).thenReturn(first, List.of());
        when(repository.archive(first, "terminal-errand-archive:90d")).thenReturn(2);

        AccountArchiveJob job = new AccountArchiveJob(repository, directTransaction(), true, 90, 2, 5);

        assertEquals(2, job.archive());
        verify(repository).archive(first, "terminal-errand-archive:90d");
    }

    @Test
    @DisplayName("关闭保留策略时不做任何查询/归档")
    void disabledSkipsEverything() {
        AccountArchiveJob job = new AccountArchiveJob(repository, directTransaction(), false, 90, 200, 20);
        assertEquals(0, job.archive());
        verifyNoInteractions(repository);
    }

    @Test
    @DisplayName("仓库异常只告警，job 不抛出")
    void repositoryFailureIsIsolated() {
        when(repository.lockArchiveCandidates(90, 200))
                .thenThrow(new IllegalStateException("db down"));
        AccountArchiveJob job = new AccountArchiveJob(repository, directTransaction(), true, 90, 200, 20);
        assertEquals(0, job.archive());
    }
}
