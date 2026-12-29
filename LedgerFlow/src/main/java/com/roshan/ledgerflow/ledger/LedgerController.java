package com.roshan.ledgerflow.ledger;

import com.roshan.ledgerflow.auth.MerchantContext;
import com.roshan.ledgerflow.common.PageResponse;
import com.roshan.ledgerflow.ledger.dto.BalanceResponse;
import com.roshan.ledgerflow.ledger.dto.LedgerEntryResponse;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
public class LedgerController {

    private final LedgerQueryService ledgerQueryService;

    public LedgerController(LedgerQueryService ledgerQueryService) {
        this.ledgerQueryService = ledgerQueryService;
    }

    @GetMapping("/v1/balance")
    public BalanceResponse getBalance(
            @RequestParam(defaultValue = "INR")
            @Pattern(regexp = "[A-Z]{3}", message = "Currency must be a three-letter uppercase code")
            String currency
    ) {
        UUID merchantId = MerchantContext.get().merchantId();
        return ledgerQueryService.getMerchantBalance(merchantId, currency);
    }

    @GetMapping("/v1/ledger/entries")
    public PageResponse<LedgerEntryResponse> listEntries(
            @RequestParam(defaultValue = "INR")
            @Pattern(regexp = "[A-Z]{3}", message = "Currency must be a three-letter uppercase code")
            String currency,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit,
            @RequestParam(required = false) String cursor
    ) {
        UUID merchantId = MerchantContext.get().merchantId();
        return ledgerQueryService.listMerchantEntries(merchantId, currency, limit, cursor);
    }
}
