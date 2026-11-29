package com.nsure.rating;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Map;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * NS-SH03-001: the explicit inputs a pricing request must carry for a product on a date (effective date, currency,
 * product version, each plan's rate version). Quote screens read this and send the values; the pricing endpoints
 * refuse a request without them instead of defaulting.
 */
@RestController
public class PricingInputsController {

    private final RatingInputs inputs;

    public PricingInputsController(RatingInputs inputs) {
        this.inputs = inputs;
    }

    @GetMapping("/portfolio/pricing-inputs")
    @Transactional(readOnly = true)
    public Map<String, Object> expected(@RequestParam String product, @RequestParam(required = false) String date) {
        LocalDate day;
        try {
            day = date == null || date.isBlank() ? com.nsure.common.BusinessTime.today() : LocalDate.parse(date.trim());
        } catch (DateTimeParseException ex) {
            throw new com.nsure.common.exception.InvalidFieldException("date", "date must look like 2026-12-01.");
        }
        return inputs.expected(product, day);
    }
}
