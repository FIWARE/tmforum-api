package org.fiware.tmforum.product;

import io.github.wistefan.mapping.UnmappedProperty;
import org.fiware.tmforum.accesspolicy.ComposedReference;
import org.fiware.tmforum.accesspolicy.PolicyAction;
import org.fiware.tmforum.accesspolicy.ResolvedPolicies;
import org.fiware.tmforum.accesspolicy.UnreadablePolicy;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ProductOfferingPolicyCarrierTest {

	private static final ObjectMapper OBJECT_MAPPER = JsonMapper.builder().build();
	private static final ProductOfferingPolicyCarrier CARRIER = new ProductOfferingPolicyCarrier(OBJECT_MAPPER);

	private static final String OFFERING_ID = "urn:ngsi-ld:product-offering:o";
	private static final String UC1_TERM_RESOURCE = "/access-policy/uc1-product-offering-term.json";
	private static final String UC1_ACCESS_UID = "https://mp-operation.org/policy/offering/k8s-eu/access";
	private static final String UC1_CONTRACT_UID = "https://mp-operation.org/policy/offering/k8s-eu/contract";
	private static final String SPECIFICATION_ID = "urn:ngsi-ld:product-specification:s";
	private static final String FIRST_CATEGORY_ID = "urn:ngsi-ld:category:first";
	private static final String SECOND_CATEGORY_ID = "urn:ngsi-ld:category:second";
	private static final String OTHER_PROPERTY = "otherPolicy";
	/** The pre-AP-24 term binding that is no longer read. */
	private static final String CONTRACT_POLICY = "contractPolicy";
	private static final String SECOND_ACCESS = "productOfferingTerm[1].accessPolicy";
	/** Stands for a label that fell back to the policy's digest. */
	private static final String DIGEST_LABEL = "<digest>";
	private static final String SCOPE_LESS_UID = "urn:policy:scope-less";
	private static final String SCOPE_LESS_POLICY = """
			{"@context": {"odrl": "http://www.w3.org/ns/odrl/2/"},
			 "odrl:uid": "urn:policy:scope-less",
			 "odrl:permission": {"odrl:action": {"@id": "odrl:read"}}}""";
	private static final String UID_LESS_POLICY = """
			{"@context": {"odrl": "http://www.w3.org/ns/odrl/2/", "dspace": "https://w3id.org/dspace/2024/1/"},
			 "odrl:permission": {"dspace:scope": "catalog", "odrl:action": {"@id": "odrl:read"}}}""";
	private static final String STRING_VALUE = "not a policy";
	private static final String PLAIN_ID = "plain-id";

	static Stream<Arguments> offerings() {
		JsonNode uc1Term = uc1Term();
		return Stream.of(
				Arguments.of("UC-1 term at catalog", offering(uc1PolicyTerm(uc1Term)), PolicyAction.READ,
						List.of(UC1_ACCESS_UID), List.of()),
				Arguments.of("UC-1 term at contract negotiation ignores its contractPolicy",
						offering(uc1PolicyTerm(uc1Term)), PolicyAction.USE, List.of(), List.of()),
				Arguments.of("UC-1 contract rules as top-level accessPolicy",
						topLevel(uc1Term.get(CONTRACT_POLICY)), PolicyAction.USE,
						List.of(UC1_CONTRACT_UID), List.of()),
				Arguments.of("top-level and term accessPolicy together", withTopLevel(
								offering(uc1PolicyTerm(uc1Term)), uc1Term.get(CONTRACT_POLICY)),
						PolicyAction.READ, List.of(UC1_CONTRACT_UID, UC1_ACCESS_UID), List.of()),
				Arguments.of("UC-1 policies as maps", offering(term(
								property(ProductOfferingPolicyCarrier.ACCESS_POLICY,
										OBJECT_MAPPER.convertValue(uc1Term.get(ProductOfferingPolicyCarrier.ACCESS_POLICY),
												Map.class)))),
						PolicyAction.READ, List.of(UC1_ACCESS_UID), List.of()),
				Arguments.of("a scope-less term policy is forwarded", offering(term(
								property(ProductOfferingPolicyCarrier.ACCESS_POLICY, OBJECT_MAPPER.readTree(SCOPE_LESS_POLICY)))),
						PolicyAction.READ, List.of(SCOPE_LESS_UID), List.of()),
				Arguments.of("a policy without uid and a non-object contractPolicy", offering(term(
								property(ProductOfferingPolicyCarrier.ACCESS_POLICY, OBJECT_MAPPER.readTree(UID_LESS_POLICY)),
								property(CONTRACT_POLICY, STRING_VALUE))),
						PolicyAction.READ, List.of(DIGEST_LABEL), List.of()),
				Arguments.of("an unreadable policy keeps its term index", offering(
								term(property(OTHER_PROPERTY, STRING_VALUE)),
								term(property(ProductOfferingPolicyCarrier.ACCESS_POLICY, STRING_VALUE))),
						PolicyAction.READ, List.of(), List.of(SECOND_ACCESS)),
				Arguments.of("a term without policy keys", offering(term(property(OTHER_PROPERTY, STRING_VALUE))),
						PolicyAction.READ, List.of(), List.of()),
				Arguments.of("no terms", new ProductOffering(OFFERING_ID), PolicyAction.READ, List.of(), List.of()),
				Arguments.of("null terms, properties and property entries",
						offering(null, new ProductOfferingTerm(), term((UnmappedProperty) null)),
						PolicyAction.READ, List.of(), List.of()));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("offerings")
	void resolvesTermPolicies(String description, ProductOffering offering, PolicyAction action,
			List<String> expectedLabels, List<String> expectedUnreadableLocations) {
		ResolvedPolicies resolved = CARRIER.resolve(offering, action, true);

		assertEquals(expectedLabels, labels(resolved), description);
		assertEquals(expectedUnreadableLocations,
				resolved.unreadable().stream().map(UnreadablePolicy::location).toList(), description);
	}

	private static List<String> labels(ResolvedPolicies resolved) {
		return resolved.policies().entrySet().stream()
				.map(entry -> entry.getKey().equals(entry.getValue().label()) ? DIGEST_LABEL : entry.getValue().label())
				.toList();
	}

	/** A category list on the offering and the references it adds after the specification's. */
	private record Categories(String name, List<CategoryRef> refs, List<ComposedReference> expected) {
	}

	static Stream<Arguments> compositions() {
		ComposedReference specification = new ComposedReference(SPECIFICATION_ID, ProductSpecification.class);
		ComposedReference firstCategory = new ComposedReference(FIRST_CATEGORY_ID, Category.class);
		ComposedReference secondCategory = new ComposedReference(SECOND_CATEGORY_ID, Category.class);
		return Stream.of(
				new Categories("no categories", null, List.of()),
				new Categories("an empty category list", List.of(), List.of()),
				new Categories("one category", List.of(new CategoryRef(FIRST_CATEGORY_ID)), List.of(firstCategory)),
				new Categories("two categories and a null entry",
						Arrays.asList(new CategoryRef(FIRST_CATEGORY_ID), null, new CategoryRef(SECOND_CATEGORY_ID)),
						List.of(firstCategory, secondCategory)))
				.flatMap(categories -> Stream.of(
						Arguments.of("no specification, " + categories.name(), null, categories.refs(),
								categories.expected()),
						Arguments.of("a specification, " + categories.name(),
								new ProductSpecificationRef(SPECIFICATION_ID), categories.refs(),
								Stream.concat(Stream.of(specification), categories.expected().stream()).toList())));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("compositions")
	void composedOfItsSpecificationThenItsCategories(String description, ProductSpecificationRef specification,
			List<CategoryRef> categories, List<ComposedReference> expected) {
		ProductOffering offering = new ProductOffering(OFFERING_ID);
		offering.setProductSpecification(specification);
		offering.setCategory(categories);

		assertEquals(expected, CARRIER.composedOf(offering), description);
	}

	private static ProductOffering offering(ProductOfferingTerm... terms) {
		ProductOffering offering = new ProductOffering(OFFERING_ID);
		offering.setProductOfferingTerm(Arrays.asList(terms));
		return offering;
	}

	private static ProductOffering topLevel(Object policy) {
		return withTopLevel(new ProductOffering(OFFERING_ID), policy);
	}

	private static ProductOffering withTopLevel(ProductOffering offering, Object policy) {
		offering.setAdditionalProperties(new ArrayList<>(List.of(
				property(ProductOfferingPolicyCarrier.ACCESS_POLICY, policy))));
		return offering;
	}

	private static ProductOfferingTerm term(UnmappedProperty... properties) {
		ProductOfferingTerm term = new ProductOfferingTerm();
		term.setAdditionalProperties(new ArrayList<>(Arrays.asList(properties)));
		return term;
	}

	private static UnmappedProperty property(String name, Object value) {
		return new UnmappedProperty(name, value);
	}

	private static ProductOfferingTerm uc1PolicyTerm(JsonNode uc1Term) {
		return term(
				property(ProductOfferingPolicyCarrier.ACCESS_POLICY,
						uc1Term.get(ProductOfferingPolicyCarrier.ACCESS_POLICY)),
				property(CONTRACT_POLICY,
						uc1Term.get(CONTRACT_POLICY)));
	}

	private static JsonNode uc1Term() {
		try (InputStream term = ProductOfferingPolicyCarrierTest.class.getResourceAsStream(UC1_TERM_RESOURCE)) {
			return OBJECT_MAPPER.readTree(term);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	static Stream<Arguments> typeSegments() {
		return Stream.of(
				Arguments.of("its own type", OFFERING_ID, true),
				Arguments.of("another type", SPECIFICATION_ID, false),
				Arguments.of("no type segment", PLAIN_ID, false));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("typeSegments")
	void hasOwnTypeOnlyForItsTypeSegment(String description, String id, boolean expected) {
		assertEquals(expected, CARRIER.hasOwnType(new ProductOffering(OFFERING_ID), URI.create(id)));
	}
}
