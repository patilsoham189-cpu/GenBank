package com.genbank.apnabank.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;

/**
 * DTO for CBS Admin teller credit operations.
 */
@Getter
@Setter
@NoArgsConstructor
public class AdminCreditRequest {

    @NotNull(message = "Customer selection is required")
    private Long userId;

    @NotNull(message = "Credit amount is required")
    @DecimalMin(value = "1.00", message = "Minimum credit amount is ₹1.00")
    @DecimalMax(value = "100000.00", message = "Maximum single teller credit is ₹1,00,000.00")
    @Digits(integer = 10, fraction = 2, message = "Amount must have at most 2 decimal places")
    private BigDecimal amount;

    @Size(max = 120, message = "Narration must not exceed 120 characters")
    private String narration;
}
