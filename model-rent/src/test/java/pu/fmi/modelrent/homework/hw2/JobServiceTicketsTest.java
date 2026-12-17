package pu.fmi.modelrent.homework.hw2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import java.math.BigDecimal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import pu.fmi.modelrent.exception.ModelRentException;
import pu.fmi.modelrent.external.BillingService;
import pu.fmi.modelrent.external.NotificationService;
import pu.fmi.modelrent.external.PaymentDeclinedException;
import pu.fmi.modelrent.model.Client;
import pu.fmi.modelrent.model.Job;
import pu.fmi.modelrent.model.enums.JobStatus;
import pu.fmi.modelrent.model.enums.Role;
import pu.fmi.modelrent.repository.ModelRepository;
import pu.fmi.modelrent.service.JobService;
import pu.fmi.modelrent.service.PriceCalculator;

/**
 * Домашна работа 2: Поддръжката на ModelRent.
 *
 * <p>Всички тестове от домашното се пишат в този клас. Полетата, анотациите, {@code @BeforeEach} и
 * помощните методи ги добавяте вие. Пример за тест към тикет: {@link TicketExampleTest}.
 */
@ExtendWith(MockitoExtension.class)
class JobServiceTicketsTest {

  @Mock private BillingService billingService;
  @Mock private NotificationService notificationService;

  private JobService jobService;

  @BeforeEach
  void setUp() {
    jobService = new JobService(
        new ModelRepository(), new PriceCalculator(), notificationService, billingService);
  }

  // ==================== Част 1. Тестът, на който никой не вярва ====================

  // 1а. Старият тест чака 1,5 s за плащането и още 2 s за имейла при успешно плащане.
  // Симулираната банка отказва случайно около 10% от плащанията и JobService хвърля
  // ModelRentException с „Payment declined“.
  // При пробния пуск 5 от 50 опита се провалиха за около 1,53 s, а успешните отнеха около 3,55 s.
  @Test
  void completesJobAndChargesBeforeSendingNotification() {
    Client ana = new Client("Ана", Role.STUDENT);
    Job job = submitAndStartJob(ana, 10_000);
    verifyNoInteractions(billingService, notificationService);

    jobService.completeJob(job.getId());

    assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED);
    assertThat(job.getModel().isBusy()).isFalse();
    assertThat(ana.getUsedTokensThisMonth()).isEqualTo(10_000L);

    InOrder completionCalls = inOrder(billingService, notificationService);
    completionCalls.verify(billingService).charge(ana, job.getPrice());
    completionCalls.verify(notificationService).send(ana, "Job #1 completed");
    verifyNoMoreInteractions(billingService, notificationService);
  }

  // ==================== Част 2. Пощенската кутия: основателно или не? ====================

  // Тикет #101: НЕОСНОВАТЕЛНО - задачата остава RUNNING със зает модел, а при отказ няма отчетени токени или имейл.
  @Test
  void declinedPaymentKeepsJobRunningWithoutUpdatingQuotaOrSendingEmail() {
    Client ana = spy(new Client("Ана", Role.STUDENT));
    Job job = submitAndStartJob(ana, 10_000);
    doThrow(new PaymentDeclinedException("Card declined"))
        .when(billingService).charge(ana, job.getPrice());

    assertThatThrownBy(() -> jobService.completeJob(job.getId()))
        .isExactlyInstanceOf(ModelRentException.class)
        .hasMessage("Payment declined");

    assertThat(job.getStatus()).isEqualTo(JobStatus.RUNNING);
    assertThat(job.getModel().isBusy()).isTrue();
    assertThat(ana.getUsedTokensThisMonth()).isZero();
    verify(ana, never()).addUsedTokens(anyLong());
    verifyNoInteractions(notificationService);
  }

  // Тикет #102: НЕОСНОВАТЕЛНО - задачата за 0.00 приключва и изпраща имейл без опит за плащане.
  @Test
  void zeroPriceJobCompletesAndSendsEmailWithoutCharging() {
    Client maria = new Client("Мария", Role.PHD);
    Job job = submitAndStartJob(maria, 1);
    assertThat(job.getPrice()).isEqualByComparingTo("0.00");

    jobService.completeJob(job.getId());

    verify(billingService, never()).charge(any(), any());
    assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED);
    verify(notificationService).send(maria, "Job #1 completed");
  }

  // Тикет #103: НЕОСНОВАТЕЛНО - задачата приключва и се таксува дори при грешка при изпращането на имейла.
  @Test
  void emailFailureDoesNotPreventCompletionOrCharge() {
    Client georgi = new Client("Георги", Role.PARTNER);
    Job job = submitAndStartJob(georgi, 10_000);
    doThrow(new RuntimeException("SMTP unavailable"))
        .when(notificationService).send(georgi, "Job #1 completed");

    assertThatCode(() -> jobService.completeJob(job.getId())).doesNotThrowAnyException();

    assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED);
    assertThat(job.getModel().isBusy()).isFalse();
    assertThat(georgi.getUsedTokensThisMonth()).isEqualTo(10_000L);
    verify(billingService).charge(georgi, new BigDecimal("1.00"));
    verify(notificationService).send(georgi, "Job #1 completed");
  }

  // Тикет #104: НЕОСНОВАТЕЛНО - от двата опита само успешният таксува клиента, отчита токени и изпраща имейл.
  @Test
  void retryAfterDeclineRecordsUsageAndSendsEmailOnce() {
    Client ana = spy(new Client("Ана", Role.STUDENT));
    Job job = submitAndStartJob(ana, 10_000);
    BigDecimal price = job.getPrice();
    doThrow(new PaymentDeclinedException("Card declined"))
        .doNothing()
        .when(billingService).charge(ana, price);

    assertThatThrownBy(() -> jobService.completeJob(job.getId()))
        .isExactlyInstanceOf(ModelRentException.class)
        .hasMessage("Payment declined");

    assertThat(job.getStatus()).isEqualTo(JobStatus.RUNNING);
    assertThat(job.getModel().isBusy()).isTrue();
    assertThat(ana.getUsedTokensThisMonth()).isZero();
    verify(billingService).charge(ana, price);
    verify(ana, never()).addUsedTokens(anyLong());
    verifyNoInteractions(notificationService);

    jobService.completeJob(job.getId());

    assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED);
    assertThat(job.getModel().isBusy()).isFalse();
    assertThat(ana.getUsedTokensThisMonth()).isEqualTo(10_000L);
    verify(billingService, times(2)).charge(ana, price);
    verify(ana).addUsedTokens(anyLong());
    verify(notificationService).send(ana, "Job #1 completed");
    verifyNoMoreInteractions(billingService, notificationService);
  }

  // Тикет #105: ОСНОВАТЕЛНО - задачата струва 0.00, а изразходваният токен се отчита в месечната квота.
  @Test
  void freeJobStillCountsAgainstTokenQuota() {
    Client maria = new Client("Мария", Role.PHD);
    Job job = submitAndStartJob(maria, 1);
    assertThat(job.getPrice()).isEqualByComparingTo("0.00");
    assertThat(maria.getUsedTokensThisMonth()).isZero();

    jobService.completeJob(job.getId());

    assertThat(maria.getUsedTokensThisMonth()).isEqualTo(1L);
    verifyNoInteractions(billingService);
  }

  private Job submitAndStartJob(Client client, long tokens) {
    Job job = jobService.submitJob(client, "maritsa-small-1", tokens);
    jobService.startJob(job.getId());
    return job;
  }
}
