package com.nsure.config;

import com.nsure.portfolio.CoverTier;
import com.nsure.portfolio.InsuranceProduct;
import com.nsure.portfolio.ProductConfigVersion;
import com.nsure.portfolio.ProductConfiguration;
import com.nsure.portfolio.ProductGoldenCase;
import com.nsure.portfolio.ProductVersion;
import com.nsure.rating.LifeAssuredRule;
import com.nsure.rating.RateTable;
import com.nsure.rating.RateTableItem;
import com.nsure.rating.RateTableVersion;
import com.nsure.reference.Courtesy;
import com.nsure.reference.Gender;
import com.nsure.reference.PayoutMethod;
import com.nsure.reference.PremiumFrequency;
import com.nsure.reference.ProofOfIdentity;
import com.nsure.reference.RelationshipScreenFilter;
import com.nsure.reference.RelationshipScreenFilterItem;
import com.nsure.reference.RelationshipType;
import com.nsure.security.domain.Permission;
import com.nsure.security.domain.Role;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The application's read caches (Caffeine, see {@link CacheConfig}) and which stored rows each one is built from.
 *
 * <p>Only read-mostly data that is the same for every caller is cached: reference lists, the product catalogue and
 * product configurations, rate-table summaries, the role and permission catalogue, the metric dictionary and the
 * interface register. Nothing per customer, no balance and nothing a write decides on is cached, and a cached read
 * that needs a permission is looked up only after the caller's permission has been checked.
 *
 * <p>Every JPA insert, update or delete of an entity listed in {@link #ENTITY_CACHES} evicts its caches
 * ({@link CacheEvictionListener}); the few writes made with plain SQL evict explicitly. Entries also expire after
 * {@code nsure.cache.ttl-minutes}, which bounds staleness between application nodes.
 */
public final class Caches {

    /** Premium frequencies, relationships, courtesies, identity types, payout methods, genders. */
    public static final String REFERENCE = "reference";
    /** The product catalogue (workspace and public landing page). */
    public static final String PRODUCTS = "products";
    /** Rate-table summaries (Products & pricing → Rate tables). */
    public static final String RATE_TABLES = "rateTables";
    /** Product configurations (Product studio). */
    public static final String PRODUCT_CONFIGS = "productConfigs";
    /** The role and permission catalogue shown to administrators (not a user's own authorities). */
    public static final String SECURITY_CATALOGUE = "securityCatalogue";
    /** The metric dictionary (SH13) and the approval status of each metric. */
    public static final String METRICS = "metricDictionary";
    /** The interface register (SH12): which interfaces exist and whether each is available. */
    public static final String INTERFACES = "interfaceRegister";

    public static final List<String> ALL = List.of(REFERENCE, PRODUCTS, RATE_TABLES, PRODUCT_CONFIGS,
            SECURITY_CATALOGUE, METRICS, INTERFACES);

    /** Product, plan, pricing and reference rows feed the catalogue views, so a change to any of them evicts all. */
    private static final Set<String> CATALOGUE = Set.of(REFERENCE, PRODUCTS, RATE_TABLES, PRODUCT_CONFIGS);

    static final Map<Class<?>, Set<String>> ENTITY_CACHES = Map.ofEntries(
            Map.entry(InsuranceProduct.class, CATALOGUE),
            Map.entry(CoverTier.class, CATALOGUE),
            Map.entry(ProductVersion.class, CATALOGUE),
            Map.entry(ProductConfiguration.class, CATALOGUE),
            Map.entry(ProductConfigVersion.class, CATALOGUE),
            Map.entry(ProductGoldenCase.class, CATALOGUE),
            Map.entry(RateTable.class, CATALOGUE),
            Map.entry(RateTableVersion.class, CATALOGUE),
            Map.entry(RateTableItem.class, CATALOGUE),
            Map.entry(LifeAssuredRule.class, CATALOGUE),
            Map.entry(PremiumFrequency.class, CATALOGUE),
            Map.entry(RelationshipType.class, CATALOGUE),
            Map.entry(RelationshipScreenFilter.class, CATALOGUE),
            Map.entry(RelationshipScreenFilterItem.class, CATALOGUE),
            Map.entry(Courtesy.class, CATALOGUE),
            Map.entry(ProofOfIdentity.class, CATALOGUE),
            Map.entry(PayoutMethod.class, CATALOGUE),
            Map.entry(Gender.class, CATALOGUE),
            Map.entry(Role.class, Set.of(SECURITY_CATALOGUE)),
            Map.entry(Permission.class, Set.of(SECURITY_CATALOGUE)));

    private Caches() {
    }

    /**
     * Read-through: the cached value for {@code key}, loading (and caching) it when absent. For reads that need a
     * permission, call this only after the caller's permission has been checked. Without the cache (caching
     * switched off) it simply loads.
     */
    public static <T> T read(CacheManager manager, String cache, Object key, Supplier<T> loader) {
        Cache target = manager.getCache(cache);
        if (target == null) {
            return loader.get();
        }
        try {
            return target.get(key, loader::get);
        } catch (Cache.ValueRetrievalException ex) {
            if (ex.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw ex;
        }
    }

    /**
     * Clears the named caches now and again when the current transaction (if any) ends: for the few writes made with
     * plain SQL, which the entity listener does not see.
     */
    public static void evict(CacheManager manager, String... caches) {
        clear(manager, caches);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    clear(manager, caches);
                }
            });
        }
    }

    private static void clear(CacheManager manager, String... caches) {
        for (String name : caches) {
            Cache target = manager.getCache(name);
            if (target != null) {
                target.clear();
            }
        }
    }

    /** The caches built from rows of this entity type (or a subclass of one); empty when none. */
    public static Set<String> forEntity(Class<?> type) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            Set<String> names = ENTITY_CACHES.get(c);
            if (names != null) {
                return names;
            }
        }
        return Set.of();
    }
}
