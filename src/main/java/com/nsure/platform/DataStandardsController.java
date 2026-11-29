package com.nsure.platform;

import com.nsure.common.Money;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** NS-DAT-002 / NS-DAT-003: the effective-dating check across versioned data, and the money rounding policy. */
@RestController
public class DataStandardsController {

    private final VersionedDataCheck versions;

    public DataStandardsController(VersionedDataCheck versions) {
        this.versions = versions;
    }

    /** Each versioned dataset's effective/recorded-at pattern and any overlapping versions. */
    @GetMapping("/platform/versioned-data")
    public List<Map<String, Object>> versionedData() {
        return versions.check();
    }

    /** Currency minor units, rounding mode and stage: how every screen and calculation rounds money. */
    @GetMapping("/public/money-policy")
    public Map<String, Object> moneyPolicy() {
        return Money.policy();
    }
}
