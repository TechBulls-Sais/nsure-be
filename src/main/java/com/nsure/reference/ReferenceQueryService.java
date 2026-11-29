package com.nsure.reference;

import com.nsure.config.Caches;
import org.springframework.cache.annotation.Cacheable;

import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Reference lists are cached ({@link com.nsure.config.Caches#REFERENCE}); any change to their rows evicts them. */
@Service
public class ReferenceQueryService {

    public static final Set<String> SCREENS = Set.of("life-assured", "family-details", "beneficiary");

    private final ReferenceRepository data;

    public ReferenceQueryService(ReferenceRepository data) {
        this.data = data;
    }

    @Transactional(readOnly = true)
    @Cacheable(cacheNames = Caches.REFERENCE, key = "'frequencies'")
    public List<PremiumFrequency> frequencies() {
        return data.frequencies();
    }

    @Transactional(readOnly = true)
    @Cacheable(cacheNames = Caches.REFERENCE, key = "'relationships:' + (#p0 == null ? '' : #p0)")
    public List<RelationshipType> relationships(String screen) {
        if (screen == null || screen.isBlank()) {
            return data.relationships();
        }
        if (!SCREENS.contains(screen)) {
            throw new IllegalArgumentException("Unknown screen " + screen);
        }
        List<RelationshipType> filtered = data.relationshipsForScreen(screen);
        return filtered.isEmpty() ? data.relationships() : filtered;
    }

    @Transactional(readOnly = true)
    @Cacheable(cacheNames = Caches.REFERENCE, key = "'courtesies'")
    public List<Courtesy> courtesies() {
        return data.courtesies();
    }

    @Transactional(readOnly = true)
    @Cacheable(cacheNames = Caches.REFERENCE, key = "'identityTypes'")
    public List<ProofOfIdentity> identityTypes() {
        return data.identityTypes();
    }

    @Transactional(readOnly = true)
    @Cacheable(cacheNames = Caches.REFERENCE, key = "'payoutMethods'")
    public List<PayoutMethod> payoutMethods() {
        return data.payoutMethods();
    }

    @Transactional(readOnly = true)
    @Cacheable(cacheNames = Caches.REFERENCE, key = "'genders'")
    public List<Gender> genders() {
        return data.genders();
    }
}
