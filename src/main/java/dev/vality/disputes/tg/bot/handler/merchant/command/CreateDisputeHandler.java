package dev.vality.disputes.tg.bot.handler.merchant.command;

import dev.vality.damsel.payment_processing.Invoice;
import dev.vality.damsel.payment_processing.InvoiceNotFound;
import dev.vality.disputes.merchant.Attachment;
import dev.vality.disputes.merchant.DisputeParams;
import dev.vality.disputes.tg.bot.converter.UpdateToAttachmentConverter;
import dev.vality.disputes.tg.bot.dao.MerchantDisputeDao;
import dev.vality.disputes.tg.bot.domain.enums.DisputeStatus;
import dev.vality.disputes.tg.bot.domain.tables.pojos.MerchantDispute;
import dev.vality.disputes.tg.bot.dto.DisputeInfoDto;
import dev.vality.disputes.tg.bot.dto.MerchantMessageDto;
import dev.vality.disputes.tg.bot.dto.command.CreateDisputeCommand;
import dev.vality.disputes.tg.bot.exception.*;
import dev.vality.disputes.tg.bot.handler.merchant.MerchantMessageHandler;
import dev.vality.disputes.tg.bot.service.Polyglot;
import dev.vality.disputes.tg.bot.service.TelegramApiService;
import dev.vality.disputes.tg.bot.service.command.impl.CreateDisputeCommandParser;
import dev.vality.disputes.tg.bot.service.external.DisputesApiService;
import dev.vality.disputes.tg.bot.service.external.HellgateService;
import dev.vality.disputes.tg.bot.util.InvoiceUtil;
import dev.vality.disputes.tg.bot.util.PolyglotUtil;
import dev.vality.disputes.tg.bot.util.TelegramUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static dev.vality.disputes.tg.bot.util.FormatUtil.formatPaymentId;
import static dev.vality.disputes.tg.bot.util.FormatUtil.prepareForLog;
import static dev.vality.disputes.tg.bot.util.TelegramUtil.extractText;
import static dev.vality.disputes.tg.bot.util.TelegramUtil.hasAttachment;

@Slf4j
@Component
@RequiredArgsConstructor
public class CreateDisputeHandler implements MerchantMessageHandler {

    private final MerchantDisputeDao merchantDisputeDao;
    private final Polyglot polyglot;
    private final DisputesApiService disputesApiService;
    private final HellgateService hellgateService;
    private final UpdateToAttachmentConverter attachmentConverter;
    private final TelegramApiService telegramApiService;
    private final CreateDisputeCommandParser createDisputeCommandParser;

    @Override
    public boolean filter(MerchantMessageDto message) {
        var update = message.getUpdate();
        String messageText = extractText(update);
        if (messageText == null) {
            return false;
        }

        return createDisputeCommandParser.canParse(messageText);
    }

    @Override
    @Transactional
    public void handle(MerchantMessageDto message) throws TelegramApiException {
        log.info("[{}] Processing create dispute request", message.getUpdate().getUpdateId());
        Update update = message.getUpdate();
        String messageText = extractText(update);
        log.info("[{}] Extracted text: {}", update.getUpdateId(), prepareForLog(messageText));
        
        var createDisputeCommand = createDisputeCommandParser.parse(messageText);
        Locale replyLocale = polyglot.getLocale(message.getMerchantChat().getLocale());
        
        if (createDisputeCommand.hasValidationError()) {
            sendErrorMessageToUser(createDisputeCommand, replyLocale, update);
            return;
        }
        
        handle(message, createDisputeCommand.getDisputeInfo(), replyLocale);
    }

    public void handle(MerchantMessageDto message,
                       DisputeInfoDto generalDisputeInfo, Locale replyLocale) {
        var update = message.getUpdate();
        var attachmentUpdates = message.getAttachmentUpdates() == null
                ? List.of(update) : message.getAttachmentUpdates();
        if (attachmentUpdates.stream().noneMatch(TelegramUtil::hasAttachment)) {
            log.warn("[{}] Attachment missing", update.getUpdateId());
            String reply = polyglot.getText(replyLocale, "error.input.attachment-missing");
            telegramApiService.sendReplyTo(reply, update);
            return;
        }

        // Enrich payment context with data from hellgate
        try {
            fillMissingPaymentInfo(generalDisputeInfo);
        } catch (InvoiceNotFound e) {
            String reply = polyglot.getText(replyLocale, "error.processing.invoice-not-found");
            telegramApiService.sendReplyTo(reply, update);
            return;
        } catch (PaymentNotStartedException e) {
            log.error("[{}] PaymentNotStartedException occurred", update.getUpdateId());
            String reply = polyglot.getText(replyLocale, "error.input.payment-not-started");
            telegramApiService.sendReplyTo(reply, update);
            return;
        } catch (Exception e1) {
            log.error("[{}] Error filling payment info", update.getUpdateId(), e1);
            String reply = polyglot.getText(replyLocale, "error.unknown");
            telegramApiService.sendReplyTo(reply, update);
            return;
        }

        // Check if dispute already exists and is not resolved
        var disputeOptional = merchantDisputeDao.getPendingDisputeByInvoiceIdAndPaymentId(generalDisputeInfo);
        if (disputeOptional.isPresent()) {
            var dispute = disputeOptional.get();
            log.info("[{}] Dispute has been already created", update.getUpdateId());
            String reply = PolyglotUtil.prepareStatusMessage(dispute, replyLocale, polyglot);
            telegramApiService.sendReplyTo(reply, update);
            return;
        }

        DisputeParams disputeParams = new DisputeParams();
        disputeParams.setInvoiceId(generalDisputeInfo.getInvoiceId());
        disputeParams.setPaymentId(generalDisputeInfo.getPaymentId());

        // Download and parse attachments
        var attachments = new ArrayList<Attachment>(attachmentUpdates.size());
        for (var attachmentUpdate : attachmentUpdates) {
            if (hasAttachment(attachmentUpdate)) {
                try {
                    attachments.add(attachmentConverter.convert(attachmentUpdate));
                } catch (TelegramApiException | IOException e) {
                    log.warn("[{}] Unable to process attachment from update {}, continuing with the remaining files",
                            update.getUpdateId(), attachmentUpdate.getUpdateId(), e);
                }
            }
        }
        if (attachments.isEmpty()) {
            log.error("[{}] Unable to process any attached file", update.getUpdateId());
            String reply = polyglot.getText(replyLocale, "error.unknown");
            telegramApiService.sendReplyTo(reply, update);
            return;
        }
        disputeParams.setAttachments(attachments);

        // Create dispute via disputes-api
        try {
            var response = disputesApiService.createDispute(disputeParams);
            log.info("[{}] Dispute has been created: {}", update.getUpdateId(), response);
            if (response.isSetSuccessResult()) {
                generalDisputeInfo.setDisputeId(response.getSuccessResult().getDisputeId());
                MerchantDispute merchantDispute = buildDispute(message, generalDisputeInfo);
                merchantDisputeDao.save(merchantDispute);
                String reply = buildDisputeCreatedReply(merchantDispute, generalDisputeInfo, replyLocale);
                telegramApiService.sendReplyTo(reply, update);
            } else {
                log.warn("[{}] This point should not be reached, check previous logs", update.getUpdateId());
            }
        } catch (PaymentNotStartedException e) {
            log.error("[{}] PaymentNotStartedException occurred", update.getUpdateId());
            String reply = polyglot.getText(replyLocale, "error.input.payment-not-started");
            telegramApiService.sendReplyTo(reply, update);
        } catch (PaymentCapturedException e1) {
            log.error("[{}] PaymentCapturedException occurred", update.getUpdateId());
            String reply = polyglot.getText(replyLocale, "error.input.payment-captured");
            telegramApiService.sendReplyTo(reply, update);
        } catch (PaymentStatusRestrictionException e2) {
            log.error("[{}] PaymentStatusRestrictionException occurred", update.getUpdateId());
            String reply = polyglot.getText(replyLocale, "error.input.payment-status-restriction");
            telegramApiService.sendReplyTo(reply, update);
        } catch (AttachmentTypeNotSupportedException e3) {
            log.error("[{}] AttachmentTypeNotSupportedException occurred", update.getUpdateId());
            String reply = polyglot.getText(replyLocale, "error.input.attachment-type-not-supported");
            telegramApiService.sendReplyTo(reply, update);
        } catch (AttachmentTooLargeException e4) {
            log.error("[{}] AttachmentTooLargeException occurred", update.getUpdateId());
            String reply = polyglot.getText(replyLocale, "error.input.attachment-too-large");
            telegramApiService.sendReplyTo(reply, update);
        } catch (PaymentExpiredException e5) {
            log.error("[{}] PaymentExpiredException occurred", update.getUpdateId());
            String reply = polyglot.getText(replyLocale, "error.input.payment-expired");
            telegramApiService.sendReplyTo(reply, update);
        } catch (Exception unknownException) {
            log.error("[{}] Unexpected error occurred", update.getUpdateId(), unknownException);
            String reply = polyglot.getText(replyLocale, "error.unknown");
            telegramApiService.sendReplyTo(reply, update);
        }
    }


    private void sendErrorMessageToUser(CreateDisputeCommand createDisputeCommand, Locale replyLocale, Update update) {
        var error = createDisputeCommand.getValidationError();
        log.warn("Command validation error: {} for command: {}", error,
                createDisputeCommand.getClass().getSimpleName());
        String replyText = polyglot.getText(replyLocale, error.getMessageKey());
        telegramApiService.sendReplyTo(replyText, update);
    }

    private String buildDisputeCreatedReply(MerchantDispute dispute, DisputeInfoDto disputeInfoDto,
                                            Locale replyLocale) {
        String invoicePaymentId = formatPaymentId(dispute.getInvoiceId(), dispute.getPaymentId());
        String extra = disputeInfoDto.getExtra() == null ? "" : disputeInfoDto.getExtra();
        return dispute.getExternalId() == null
                ? polyglot.getText(replyLocale, "dispute.created-wo-external-id", invoicePaymentId, extra)
                : polyglot.getText(replyLocale, "dispute.created", invoicePaymentId, dispute.getExternalId(), extra);
    }

    private void fillMissingPaymentInfo(DisputeInfoDto disputeInfoDto) throws InvoiceNotFound {
        Invoice invoice = hellgateService.getInvoice(disputeInfoDto.getInvoiceId());
        if (disputeInfoDto.getPaymentId() == null) {
            if (invoice.getPayments().isEmpty()) {
                throw new PaymentNotStartedException();
            }
            disputeInfoDto.setPaymentId(invoice.getPayments().getLast().getPayment().getId());
        }
        disputeInfoDto.setExternalId(invoice.getInvoice().getExternalId());
        try {
            disputeInfoDto.setExtra(InvoiceUtil.getTarget(invoice, disputeInfoDto.getPaymentId()));
        } catch (Exception e) {
            log.warn("Unable to set extra info", e);
        }
    }

    private MerchantDispute buildDispute(MerchantMessageDto message, DisputeInfoDto paymentInfo) {
        MerchantDispute dispute = new MerchantDispute();
        dispute.setId(UUID.fromString(paymentInfo.getDisputeId()));
        dispute.setCreatedAt(LocalDateTime.now());
        dispute.setUpdatedAt(LocalDateTime.now());
        dispute.setChatId(message.getMerchantChat().getId());
        dispute.setInvoiceId(paymentInfo.getInvoiceId());
        dispute.setPaymentId(paymentInfo.getPaymentId());
        dispute.setExternalId(paymentInfo.getExternalId());
        dispute.setTgMessageId(Long.valueOf(TelegramUtil.getMessage(message.getUpdate()).getMessageId()));
        dispute.setStatus(DisputeStatus.pending);
        return dispute;
    }
}
