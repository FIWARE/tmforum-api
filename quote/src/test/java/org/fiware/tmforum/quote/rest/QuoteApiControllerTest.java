package org.fiware.tmforum.quote.rest;

import org.fiware.quote.model.QuoteCreateVO;
import org.fiware.quote.model.QuoteUpdateVO;
import org.fiware.quote.model.QuoteVO;
import org.fiware.tmforum.accesspolicy.ContractPolicyCheck;
import org.fiware.tmforum.common.configuration.GeneralProperties;
import org.fiware.tmforum.common.configuration.ReferenceProperties;
import org.fiware.tmforum.common.domain.RelatedParty;
import org.fiware.tmforum.common.notification.EntityEventPublisher;
import org.fiware.tmforum.common.validation.ReferenceClassifier;
import org.fiware.tmforum.common.validation.ReferenceValidationService;
import org.fiware.tmforum.product.ProductOfferingRef;
import org.fiware.tmforum.product.ProductRefOrValue;
import org.fiware.tmforum.product.Quote;
import org.fiware.tmforum.product.QuoteItem;
import org.fiware.tmforum.quote.TMForumMapper;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.ReferenceReadRepository;
import org.fiware.tmforum.storage.StoredReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Clock;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Tests that, with access policies, every offering the contract check decides is reference-validated first, so a
 * hidden one answers 400 like an unknown id instead of skipping the contract check (AP-9).
 */
class QuoteApiControllerTest {

	private static final String QUOTE_ID = "urn:ngsi-ld:quote:1";
	private static final String OFFERING_PREFIX = "urn:ngsi-ld:product-offering:";
	private static final String DIRECT = OFFERING_PREFIX + "direct";
	private static final String INLINE = OFFERING_PREFIX + "inline";
	private static final String CUSTOMER = "urn:ngsi-ld:organization:customer";
	private static final String OTHER_CUSTOMER = "urn:ngsi-ld:organization:other";
	private static final int TYPE_SEGMENT = 2;

	/** The writes whose offerings the items' own reference check does not fully cover. */
	enum Write {
		CREATE_WITH_AN_INLINE_OFFERING, PATCH_REPOINTING_THE_CUSTOMER
	}

	private final ReferenceReadRepository references = mock(ReferenceReadRepository.class);
	private final EntityRepository repository = mock(EntityRepository.class);
	private final TMForumMapper mapper = mock(TMForumMapper.class);
	private final EntityEventPublisher publisher = mock(EntityEventPublisher.class);
	private final ContractPolicyCheck contractCheck = mock(ContractPolicyCheck.class);
	private final Set<String> lookedUp = new HashSet<>();

	@BeforeEach
	void stubLookups() {
		when(references.findReferences(any())).thenAnswer(invocation -> {
			Collection<String> ids = invocation.getArgument(0);
			lookedUp.addAll(ids);
			return Flux.fromIterable(ids).map(id -> new StoredReference(id, id.split(":")[TYPE_SEGMENT], null));
		});
		when(publisher.createWithEvent(any())).thenReturn(Mono.empty());
		when(publisher.updateWithEvent(eq(QUOTE_ID), any(), eq(Quote.class)))
				.thenAnswer(invocation -> Mono.just(invocation.getArgument(1)));
		when(mapper.map(any(Quote.class))).thenReturn(new QuoteVO());
		when(contractCheck.contractCheckFor(any(), any(), any(), any())).thenReturn(ids -> Mono.empty());
	}

	static Stream<Arguments> writes() {
		return Stream.of(
				Arguments.of(Write.CREATE_WITH_AN_INLINE_OFFERING, true, Set.of(DIRECT, INLINE)),
				Arguments.of(Write.CREATE_WITH_AN_INLINE_OFFERING, false, Set.of(DIRECT)),
				Arguments.of(Write.PATCH_REPOINTING_THE_CUSTOMER, true, Set.of(DIRECT, INLINE)),
				Arguments.of(Write.PATCH_REPOINTING_THE_CUSTOMER, false, Set.of()));
	}

	@ParameterizedTest(name = "{0}, access policies {1}")
	@MethodSource("writes")
	void validatesTheOfferingsTheContractCheckDecides(Write write, boolean accessPolicies, Set<String> expected) {
		QuoteApiController controller = new QuoteApiController(null,
				new ReferenceValidationService(references,
						new ReferenceClassifier(new ReferenceProperties(), new GeneralProperties()), null),
				repository, mapper, Clock.systemUTC(), null,
				accessPolicies ? Optional.of(contractCheck) : Optional.empty());
		controller.setEventPublisher(publisher);
		Supplier<Mono<?>> handler = switch (write) {
			case CREATE_WITH_AN_INLINE_OFFERING -> {
				QuoteCreateVO createVO = new QuoteCreateVO();
				QuoteVO mapped = new QuoteVO();
				when(mapper.map(eq(createVO), any(URI.class))).thenReturn(mapped);
				when(mapper.map(mapped)).thenReturn(quote(item(DIRECT, INLINE), CUSTOMER));
				yield () -> controller.createQuote(createVO);
			}
			case PATCH_REPOINTING_THE_CUSTOMER -> {
				QuoteUpdateVO updateVO = new QuoteUpdateVO();
				Quote patch = new Quote(QUOTE_ID);
				patch.setRelatedParty(List.of(new RelatedParty(OTHER_CUSTOMER)));
				when(mapper.map(updateVO, QUOTE_ID)).thenReturn(patch);
				when(repository.get(URI.create(QUOTE_ID), Quote.class))
						.thenReturn(Mono.just(quote(item(DIRECT, INLINE), CUSTOMER)));
				yield () -> controller.patchQuote(QUOTE_ID, updateVO);
			}
		};

		handler.get().block();

		assertEquals(expected, offeringsLookedUp());
	}

	private Set<String> offeringsLookedUp() {
		Set<String> offerings = new HashSet<>(lookedUp);
		offerings.removeIf(id -> !id.startsWith(OFFERING_PREFIX));
		return offerings;
	}

	private static Quote quote(QuoteItem item, String customer) {
		Quote quote = new Quote(QUOTE_ID);
		quote.setQuoteItem(List.of(item));
		quote.setRelatedParty(List.of(new RelatedParty(customer)));
		return quote;
	}

	private static QuoteItem item(String direct, String inline) {
		ProductRefOrValue product = new ProductRefOrValue();
		product.setProductOffering(new ProductOfferingRef(inline));
		QuoteItem item = new QuoteItem();
		item.setProductOffering(new ProductOfferingRef(direct));
		item.setProduct(product);
		return item;
	}
}
