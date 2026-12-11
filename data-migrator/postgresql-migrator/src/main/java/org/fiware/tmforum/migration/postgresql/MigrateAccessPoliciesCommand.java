package org.fiware.tmforum.migration.postgresql;

import io.github.wistefan.mapping.UnmappedProperty;
import lombok.extern.slf4j.Slf4j;
import org.fiware.tmforum.accesspolicy.CanonicalJson;
import org.fiware.tmforum.accesspolicy.CarriedPolicy;
import org.fiware.tmforum.accesspolicy.PolicyAction;
import org.fiware.tmforum.accesspolicy.PolicyBinding;
import org.fiware.tmforum.accesspolicy.PolicyCarrier;
import org.fiware.tmforum.accesspolicy.ResourceConstraintDetector;
import org.fiware.tmforum.accesspolicy.ResourceConstraintDetector.Vocabulary;
import org.fiware.tmforum.common.accesspolicy.PolicyValues;
import org.fiware.tmforum.common.domain.Entity;
import org.fiware.tmforum.common.domain.EntityWithId;
import org.fiware.tmforum.migration.postgresql.AccessPolicyStore.ListReplacement;
import org.fiware.tmforum.migration.postgresql.MigrateAccessPoliciesReport.Entry;
import org.fiware.tmforum.migration.postgresql.MigrateAccessPoliciesReport.Outcome;
import org.fiware.tmforum.product.CatalogPolicyCarrier;
import org.fiware.tmforum.product.CategoryPolicyCarrier;
import org.fiware.tmforum.product.ProductOffering;
import org.fiware.tmforum.product.ProductOfferingPolicyCarrier;
import org.fiware.tmforum.product.ProductOfferingTerm;
import org.fiware.tmforum.product.ProductSpecification;
import org.fiware.tmforum.product.ProductSpecificationPolicyCarrier;
import org.fiware.tmforum.service.CharacteristicPolicyValues;
import org.fiware.tmforum.service.ServiceSpecificationPolicyCarrier;
import org.fiware.tmforum.servicecatalog.domain.ServiceSpecification;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Moves each offering's and specification's single legacy policy (term {@code accessPolicy}, {@code authorizationPolicy}
 * characteristic) to its top-level {@code accessPolicy}, and flags bodies whose visibility or orderability changes
 * with the plain access-policy release on every governed type. Never merges bodies and never removes a term's {@code accessPolicy}, which the
 * connector still reads. Writes partial objects only, so a concurrent change of another attribute survives.
 */
@Slf4j
class MigrateAccessPoliciesCommand {

	static final String CONTRACT_POLICY = "contractPolicy";
	static final String GOVERNS_ORDERS = "now governs orders: if it should stay orderable, write its top-level "
			+ "accessPolicy by hand before deploying (its access rules plus a `use` permission); do not edit the legacy body";
	static final String UNORDERABLE = "no `use`-applicable permission: the entity becomes unorderable once deployed";
	static final String REFUSED_AT_USE = "the order and quote check refuses it fail-closed once deployed: %s may "
			+ "constrain the caller-written order or quote; constrain only the caller's attributes there";
	static final String ANY_RULE = "a rule (any action, since pdp.matches-action is false)";
	static final String USE_RULE = "a `use`-applicable rule or a policy-level key";
	static final String HIDDEN_ON_DEPLOY =
			"no `read`-applicable permission: add a `read` permission where the body should keep the entity visible";
	static final String EXACT_MATCHING_QUALIFIER = " (only under exact action matching; a PDP applying ODRL's "
			+ "`includedIn` hierarchy already grants `read` through `use`)";
	static final String PREVIOUSLY_UNREADABLE =
			"was unreadable and failed closed; it is now sent to the PDP whole and may permit: %s";
	static final String PREVIOUSLY_IGNORED_RULES =
			"these rules had no effect on visibility before and now reach the PDP at `read`: %s";
	static final String PREVIOUSLY_NOT_READ =
			"was not read by the previous release; from the deploy on it governs `read` and `use`";
	static final String MANUAL_MERGE = "%d different legacy bodies: manual merge needed";
	static final String CONFLICT = "the top-level accessPolicy differs from the legacy body";
	static final String CUSTOM_SCHEMA = "custom schema %s: must allOf tmf-access-policy.json";
	static final String CONTRACT_POLICY_DROPPED = "contractPolicy is no longer read; its rules are lost";
	static final String NOT_AN_OBJECT = "the legacy body is not a JSON object";
	private static final String PERMISSION = "permission";
	private static final String AUTHORIZATION_POLICY = CharacteristicPolicyValues.AUTHORIZATION_POLICY_VALUE_TYPE;
	// the NGSI-LD attribute names of the characteristic lists
	private static final String PRODUCT_SPEC_CHARACTERISTIC = "productSpecCharacteristic";
	private static final String SPEC_CHARACTERISTIC = "specCharacteristic";
	private static final String CONTRACT_POLICY_LOCATION = "productOfferingTerm[%d]." + CONTRACT_POLICY;

	/** {@code apply} false is the dry run; {@code removeLegacy} only ever drops {@code authorizationPolicy} characteristics. */
	record Options(boolean apply, boolean removeLegacy, URI schemaLocation, int pageSize) {

		Options {
			Objects.requireNonNull(schemaLocation, "schemaLocation");
			if (pageSize < 1) {
				throw new IllegalArgumentException("--page-size must be positive.");
			}
		}
	}

	/** A governed type: {@code migrated} ones get their legacy policy moved, the others are only flagged. */
	private record Governed(PolicyCarrier<?> carrier, boolean migrated) {
	}

	private final AccessPolicyStore store;
	private final EntityTypeRegistry registry;
	private final Vocabulary vocabulary;
	private final boolean matchesAction;
	private final Options options;
	private final List<Governed> governed;

	MigrateAccessPoliciesCommand(AccessPolicyStore store, EntityTypeRegistry registry, ObjectMapper objectMapper,
			Vocabulary vocabulary, boolean matchesAction, Options options) {
		this.store = store;
		this.registry = registry;
		this.vocabulary = vocabulary;
		this.matchesAction = matchesAction;
		this.options = options;
		// the carriers' bean gate is access-policy.enabled, which stays off here; they read the same bindings as the API
		this.governed = List.of(
				new Governed(new ProductOfferingPolicyCarrier(objectMapper), true),
				new Governed(new ProductSpecificationPolicyCarrier(objectMapper), true),
				new Governed(new ServiceSpecificationPolicyCarrier(objectMapper), true),
				new Governed(new CatalogPolicyCarrier(objectMapper), false),
				new Governed(new CategoryPolicyCarrier(objectMapper), false));
	}

	/** Runs the migration, or on a dry run only reports. Never throws: every failure is an error of the report. */
	MigrateAccessPoliciesReport run(List<String> header) {
		MigrateAccessPoliciesReport report = new MigrateAccessPoliciesReport(header);
		for (Governed type : governed) {
			for (String entityType : type.carrier().entityTypes()) {
				try {
					migrateType(entityType, type, report);
				} catch (RuntimeException e) {
					log.warn("Was not able to migrate {}.", entityType, e);
					report.error(entityType + ": " + message(e));
				}
			}
		}
		return report;
	}

	private void migrateType(String entityType, Governed type, MigrateAccessPoliciesReport report) {
		Class<?> domainClass = registry.domainClass(entityType).orElse(type.carrier().carriedType());
		Set<Object> seen = new HashSet<>();
		int offset = 0;
		long count;
		do {
			AccessPolicyStore.Page page = store.page(entityType, domainClass, offset, options.pageSize());
			count = page.totalCount();
			page.failures().forEach(failure -> report.error(entityType + " " + failure));
			for (Object entity : page.entities()) {
				Object id = ((EntityWithId) entity).getId();
				if (!seen.add(id)) {
					continue;
				}
				report.scanned(entityType);
				try {
					migrateEntity(entityType, type, entity, report);
				} catch (RuntimeException e) {
					log.warn("Was not able to migrate {}.", id, e);
					report.error(id + ": " + message(e));
				}
			}
			if (page.listed() == 0) {
				break;
			}
			offset += page.listed();
		} while (offset < count);
		if (seen.size() < count) {
			report.error(String.format("%s: read %d distinct ids, but the store counts %d; re-run to cover the rest.",
					entityType, seen.size(), count));
		}
	}

	private void migrateEntity(String type, Governed governedType, Object entity, MigrateAccessPoliciesReport report) {
		String id = String.valueOf(((EntityWithId) entity).getId());
		List<CarriedPolicy> carried = carriedPolicies(governedType.carrier(), entity);
		Set<String> legacyDigests = bound(carried, PolicyBinding.LEGACY_VISIBILITY).stream()
				.filter(policy -> policy.value() instanceof Map<?, ?>)
				.map(MigrateAccessPoliciesCommand::digest)
				.collect(Collectors.toSet());
		carried.forEach(policy -> flagVisibility(type, id, governedType.migrated(), legacyDigests, policy, report));
		if (!governedType.migrated()) {
			return;
		}
		contractPolicies(entity).forEach(location ->
				report.add(new Entry(type, id, Outcome.CONTRACT_POLICY_DROPPED, location, CONTRACT_POLICY_DROPPED)));
		List<CarriedPolicy> top = bound(carried, PolicyBinding.ACCESS_POLICY);
		top.forEach(policy -> flagOrderability(type, id, policy, report));
		List<CarriedPolicy> legacy = bound(carried, PolicyBinding.LEGACY_VISIBILITY);
		if (legacy.isEmpty()) {
			report.withoutLegacy();
			return;
		}
		Optional<CarriedPolicy> nonObject = legacy.stream().filter(policy -> !(policy.value() instanceof Map<?, ?>))
				.findFirst();
		if (nonObject.isPresent()) {
			report.add(new Entry(type, id, Outcome.SKIPPED_NOT_AN_OBJECT, nonObject.get().location(), NOT_AN_OBJECT));
			return;
		}
		Map<String, CarriedPolicy> distinct = new LinkedHashMap<>();
		legacy.forEach(policy -> distinct.putIfAbsent(digest(policy), policy));
		String locations = String.join(", ", legacy.stream().map(CarriedPolicy::location).toList());
		if (distinct.size() > 1) {
			report.add(new Entry(type, id, Outcome.SKIPPED_MANUAL_MERGE, locations,
					MANUAL_MERGE.formatted(distinct.size())));
			return;
		}
		String legacyDigest = distinct.keySet().iterator().next();
		CarriedPolicy body = distinct.values().iterator().next();
		if (!top.isEmpty()) {
			if (top.stream().allMatch(policy -> policy.value() instanceof Map<?, ?>
					&& legacyDigest.equals(digest(policy)))) {
				removeLegacyOnly(type, id, entity, report);
			} else {
				report.add(new Entry(type, id, Outcome.CONFLICT, PolicyValues.ACCESS_POLICY, CONFLICT));
			}
			return;
		}
		URI schemaLocation = ((Entity) entity).getAtSchemaLocation();
		if (schemaLocation != null && !schemaLocation.equals(options.schemaLocation())) {
			report.add(new Entry(type, id, Outcome.SKIPPED_CUSTOM_SCHEMA, locations,
					CUSTOM_SCHEMA.formatted(schemaLocation)));
			return;
		}
		Entity partial = partial(entity);
		partial.addAdditionalProperties(PolicyValues.ACCESS_POLICY, body.value());
		if (schemaLocation == null) {
			partial.setAtSchemaLocation(options.schemaLocation());
		}
		Optional<ListReplacement> removed = options.removeLegacy()
				? withoutAuthorizationPolicy(entity, partial)
				: Optional.empty();
		write(id, partial, removed);
		report.add(new Entry(type, id, Outcome.MIGRATED, body.location(), removed.isPresent()
				? "moved to accessPolicy, authorizationPolicy characteristic removed"
				: "moved to accessPolicy"));
		report.add(new Entry(type, id, Outcome.GOVERNS_ORDERS, PolicyValues.ACCESS_POLICY, GOVERNS_ORDERS));
		flagRefusedAtUse(type, id, PolicyValues.ACCESS_POLICY, (Map<?, ?>) body.value(), report);
	}

	// an earlier run without --remove-legacy migrated it; with the flag, only the characteristic goes now
	private void removeLegacyOnly(String type, String id, Object entity, MigrateAccessPoliciesReport report) {
		Entity partial = partial(entity);
		Optional<ListReplacement> removed = options.removeLegacy()
				? withoutAuthorizationPolicy(entity, partial)
				: Optional.empty();
		if (removed.isPresent()) {
			write(id, partial, removed);
			report.add(new Entry(type, id, Outcome.LEGACY_REMOVED, AUTHORIZATION_POLICY,
					"authorizationPolicy characteristic removed"));
			return;
		}
		report.add(new Entry(type, id, Outcome.SKIPPED_EQUAL, PolicyValues.ACCESS_POLICY,
				"the top-level accessPolicy already equals the legacy body"));
	}

	private void write(String id, Entity partial, Optional<ListReplacement> replacement) {
		if (options.apply()) {
			store.update(id, partial, replacement);
		}
	}

	private void flagVisibility(String type, String id, boolean migrated, Set<String> legacyDigests,
			CarriedPolicy policy, MigrateAccessPoliciesReport report) {
		if (!(policy.value() instanceof Map<?, ?> body)) {
			return;
		}
		// the previous release read the top-level binding on catalogs and categories only; a top-level copy of a
		// legacy body (written by an earlier --apply) was read through that legacy binding
		if (migrated && policy.binding() == PolicyBinding.ACCESS_POLICY && !legacyDigests.contains(digest(policy))) {
			report.add(new Entry(type, id, Outcome.PREVIOUSLY_NOT_READ, policy.location(), PREVIOUSLY_NOT_READ));
		} else {
			Optional<String> unreadable = LegacyPolicyReader.unreadable(body);
			unreadable.ifPresent(reason -> report.add(new Entry(type, id, Outcome.PREVIOUSLY_UNREADABLE,
					policy.location(), PREVIOUSLY_UNREADABLE.formatted(reason))));
			if (unreadable.isEmpty()) {
				LegacyPolicyReader.ignoredRules(body).ifPresent(reason -> report.add(new Entry(type, id,
						Outcome.PREVIOUSLY_IGNORED_RULES, policy.location(),
						PREVIOUSLY_IGNORED_RULES.formatted(reason))));
			}
		}
		try {
			if (!hasPermission(body, PolicyAction.READ)) {
				report.add(new Entry(type, id, Outcome.HIDDEN_ON_DEPLOY, policy.location(),
						hasPermission(body, PolicyAction.USE)
								? HIDDEN_ON_DEPLOY + EXACT_MATCHING_QUALIFIER
								: HIDDEN_ON_DEPLOY));
			}
		} catch (RuntimeException e) {
			report.add(new Entry(type, id, Outcome.NOT_ANALYSED, policy.location(), message(e)));
		}
	}

	private void flagOrderability(String type, String id, CarriedPolicy policy, MigrateAccessPoliciesReport report) {
		if (!(policy.value() instanceof Map<?, ?> body)) {
			return;
		}
		try {
			if (!hasPermission(body, PolicyAction.USE)) {
				report.add(new Entry(type, id, Outcome.UNORDERABLE, policy.location(), UNORDERABLE));
			}
		} catch (RuntimeException e) {
			report.add(new Entry(type, id, Outcome.NOT_ANALYSED, policy.location(), message(e)));
		}
		flagRefusedAtUse(type, id, policy.location(), body, report);
	}

	// the same check ContractPolicyCheck runs, so the flag follows the deployed pdp.matches-action
	@SuppressWarnings("unchecked")
	private void flagRefusedAtUse(String type, String id, String location, Map<?, ?> body,
			MigrateAccessPoliciesReport report) {
		if (ResourceConstraintDetector.refusedAtUse((Map<String, Object>) body, matchesAction, vocabulary)) {
			report.add(new Entry(type, id, Outcome.REFUSED_AT_USE, location,
					REFUSED_AT_USE.formatted(matchesAction ? USE_RULE : ANY_RULE)));
		}
	}

	@SuppressWarnings("unchecked")
	private boolean hasPermission(Map<?, ?> body, PolicyAction action) {
		return ResourceConstraintDetector.applicableRules((Map<String, Object>) body, action, vocabulary).stream()
				.anyMatch(rule -> PERMISSION.equals(rule.type()));
	}

	@SuppressWarnings("unchecked")
	private static <T> List<CarriedPolicy> carriedPolicies(PolicyCarrier<T> carrier, Object entity) {
		return carrier.carriedPolicies((T) entity);
	}

	private static List<CarriedPolicy> bound(List<CarriedPolicy> carried, PolicyBinding binding) {
		return carried.stream().filter(policy -> policy.binding() == binding).toList();
	}

	private static String digest(CarriedPolicy policy) {
		@SuppressWarnings("unchecked")
		Map<String, ?> body = (Map<String, ?>) policy.value();
		return CanonicalJson.policyDigest(body);
	}

	private static List<String> contractPolicies(Object entity) {
		if (!(entity instanceof ProductOffering offering) || offering.getProductOfferingTerm() == null) {
			return List.of();
		}
		List<String> locations = new ArrayList<>();
		List<ProductOfferingTerm> terms = offering.getProductOfferingTerm();
		for (int i = 0; i < terms.size(); i++) {
			List<UnmappedProperty> properties = terms.get(i) == null ? null : terms.get(i).getAdditionalProperties();
			if (properties != null && properties.stream()
					.anyMatch(property -> property != null && CONTRACT_POLICY.equals(property.getName()))) {
				locations.add(CONTRACT_POLICY_LOCATION.formatted(i));
			}
		}
		return locations;
	}

	/**
	 * Sets the characteristic list without its {@code authorizationPolicy} entries on {@code partial}; empty when there
	 * was none. The list is written whole, an emptied one removes the attribute.
	 */
	private static Optional<ListReplacement> withoutAuthorizationPolicy(Object entity, Entity partial) {
		return switch (entity) {
			case ProductSpecification specification -> without(specification.getProductSpecCharacteristic(),
					characteristic -> AUTHORIZATION_POLICY.equals(characteristic.getAtValueType()))
					.map(kept -> {
						((ProductSpecification) partial).setProductSpecCharacteristic(kept);
						ProductSpecification restore = (ProductSpecification) partial(entity);
						restore.setProductSpecCharacteristic(specification.getProductSpecCharacteristic());
						return new ListReplacement(PRODUCT_SPEC_CHARACTERISTIC, restore);
					});
			case ServiceSpecification specification -> without(specification.getSpecCharacteristic(),
					characteristic -> AUTHORIZATION_POLICY.equals(characteristic.getValueType()))
					.map(kept -> {
						((ServiceSpecification) partial).setSpecCharacteristic(kept);
						ServiceSpecification restore = (ServiceSpecification) partial(entity);
						restore.setSpecCharacteristic(specification.getSpecCharacteristic());
						return new ListReplacement(SPEC_CHARACTERISTIC, restore);
					});
			default -> Optional.empty();
		};
	}

	private static <C> Optional<List<C>> without(List<C> characteristics, Predicate<C> legacy) {
		if (characteristics == null || characteristics.stream().noneMatch(c -> c != null && legacy.test(c))) {
			return Optional.empty();
		}
		return Optional.of(characteristics.stream().filter(c -> c == null || !legacy.test(c)).toList());
	}

	// id and type only, so the adapters write nothing but what is set on it afterwards
	private static Entity partial(Object entity) {
		try {
			String id = String.valueOf(((EntityWithId) entity).getId());
			return (Entity) entity.getClass().getConstructor(String.class).newInstance(id);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException("Cannot build a partial " + entity.getClass().getName() + ".", e);
		}
	}

	private static String message(Exception e) {
		return Objects.requireNonNullElse(e.getMessage(), e.getClass().getName());
	}
}
