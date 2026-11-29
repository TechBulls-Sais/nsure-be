package com.nsure.portfolio;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.security.domain.AppUser;
import com.nsure.security.service.PlatformSecurityContext;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Product options (PACK-TERM, PACK-FUN, CC-CASH, RFP-ENDOW): the public catalogue a quote screen offers, the options a
 * policy elected, and their maintenance. Reading the catalogue needs no sign-in, like the product catalogue.
 */
@RestController
public class ProductOptionsController {

    private final ProductOptions options;
    private final PlatformSecurityContext security;
    private final EvidenceChain evidence;

    public ProductOptionsController(ProductOptions options, PlatformSecurityContext security, EvidenceChain evidence) {
        this.options = options;
        this.security = security;
        this.evidence = evidence;
    }

    /** The options, term factors and claim features of a product (all products without one). */
    @GetMapping("/public/product-options")
    @Transactional(readOnly = true)
    public Map<String, Object> catalogue(@RequestParam(required = false) String product) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("options", options.catalogue(product));
        out.put("termFactors", options.termFactors(product));
        out.put("termOptions", product == null || product.isBlank() ? List.of() : options.termOptions(product));
        out.put("claimFeatures", product == null || product.isBlank() ? options.claimFeatures()
                : options.claimFeature(product).map(List::of).orElse(List.of()));
        return out;
    }

    /** The options elected on a policy. */
    @GetMapping("/servicing/policies/{ref}/options")
    @Transactional(readOnly = true)
    public List<ProductOptions.Election> elections(@PathVariable String ref) {
        security.authenticatedUser().validateHasPermissionTo("READ_SERVICING");
        return options.elections(ref);
    }

    /** {product, code, loadingPercent?, minCover?, maxCover?, active?} */
    @PutMapping("/servicing/product-options")
    @Transactional
    public ProductOptions.OptionDef update(@RequestBody JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_BENEFIT_RULE");
        ProductOptions.OptionDef def = options.update(body, user.getUsername());
        evidence.record(user.getUsername(), "Changed product option", "ProductOption", def.product() + "/" + def.code(),
                "loading " + def.loadingPercent() + "%, cover " + def.minCover() + "–" + def.maxCover());
        return def;
    }
}
