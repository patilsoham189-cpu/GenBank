package com.genbank.apnabank.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import java.math.BigDecimal;

/**
 * DTO for fund transfer requests. Validated before processing.
 */
@Getter
@Setter
@NoArgsConstructor
public class TransferRequest {

    @NotBlank(message = "Beneficiary account number is required")
    @Pattern(regexp = "GB[0-9]+", message = "Invalid beneficiary account number format")
    private String beneficiaryAccount;

    @NotBlank(message = "IFSC code is required")
    @Pattern(regexp = "[A-Z]{4}0[A-Z0-9]{6}", message = "Invalid IFSC code format")
    private String ifscCode;

    @NotNull(message = "Amount is required")
    @DecimalMin(value = "1.00", message = "Minimum transfer amount is ₹1.00")
    @DecimalMax(value = "100000.00", message = "Maximum single transfer amount is ₹1,00,000.00")
    @Digits(integer = 10, fraction = 2, message = "Amount must have at most 2 decimal places")
    private BigDecimal amount;

    private String idempotencyKey;
}
