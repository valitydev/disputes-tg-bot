package dev.vality.disputes.tg.bot.service;

import dev.vality.disputes.provider.DisputeParams;
import dev.vality.disputes.tg.bot.dao.ProviderDisputeDao;
import dev.vality.disputes.tg.bot.dao.MerchantChatDao;
import dev.vality.disputes.tg.bot.domain.tables.pojos.MerchantDispute;
import dev.vality.disputes.tg.bot.domain.tables.pojos.ProviderChat;
import dev.vality.disputes.tg.bot.service.external.HellgateService;
import dev.vality.disputes.tg.bot.util.FormatUtil;
import dev.vality.disputes.tg.bot.util.InvoiceUtil;
import dev.vality.disputes.tg.bot.util.TemplateUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.telegram.telegrambots.meta.api.objects.InputFile;

import java.util.UUID;

import static dev.vality.disputes.tg.bot.util.PolyglotUtil.prepareFinalStatusMessage;

@Slf4j
@Service
@RequiredArgsConstructor
public class TelegramNotificationService {

    private final Polyglot polyglot;
    private final TelegramApiService telegramApiService;
    private final ProviderDisputeDao providerDisputeDao;
    private final HellgateService hellgateService;
    private final MerchantChatDao merchantChatDao;

    public void sendDisputeStatusToMerchant(MerchantDispute dispute) {
        try {
            merchantChatDao.getById(dispute.getChatId()).ifPresent(chat -> {
                var reply = prepareFinalStatusMessage(dispute, polyglot.getLocale(chat.getLocale()), polyglot);
                telegramApiService.sendReplyTo(reply, chat.getChatId(), Math.toIntExact(dispute.getTgMessageId()));
            });
        } catch (Exception e) {
            log.error("Failed to send dispute status to merchant, dispute: {}", dispute.getId(), e);
        }
    }

    @Transactional
    public void sendDisputeNotificationToProvider(ProviderChat chat, DisputeParams disputeParams,
                                                  InputFile file, UUID disputeId) {
        String text = prepareNotificationText(chat, disputeParams, disputeId);
        log.info("Sending dispute notification to provider");
        var response = telegramApiService.sendMessageWithDocument(text, chat.getSendToChatId(),
                chat.getSendToTopicId(), file);
        if (response.isEmpty()) {
            log.warn("Unable to send dispute notification to provider");
            return;
        }
        try {
            providerDisputeDao.updateTgMessageId(Long.valueOf(response.get().getMessageId()), disputeId);
        } catch (Exception e) {
            log.error("Unable to update telegram messageId, source message won't be deleted," +
                    " but manual resolution may be required", e);
            throw e;
        }
    }

    private String prepareNotificationText(ProviderChat chat, DisputeParams disputeParams, UUID disputeId) {
        if (chat.getTemplate() != null) {
            String terminalId = getTerminalId(disputeParams);
            return TemplateUtil.prepareProviderCreateDisputeTemplate(chat, disputeParams, terminalId);
        } else {
            return polyglot.getText("dispute.provider.create",
                    disputeParams.getTransactionContext().getProviderTrxId(),
                    FormatUtil.formatPaymentId(disputeParams.getTransactionContext()),
                    disputeId.toString(),
                    FormatUtil.formatOptional(disputeParams.getPayerEmail().orElse(null)),
                    FormatUtil.formatOptional(disputeParams.getRiskScore().orElse(null)));
        }
    }

    private String getTerminalId(DisputeParams disputeParams) {
        try {
            var invoice = hellgateService.getInvoice(disputeParams.getTransactionContext().getInvoiceId());
            var terminalId = InvoiceUtil.getTerminalRef(invoice,
                    disputeParams.getTransactionContext().getPaymentId()).getId();
            return String.valueOf(terminalId);
        } catch (Exception e) {
            log.error("Unable to obtain terminalRef", e);
            return "null";
        }
    }
}
