package org.fiware.tmforum.quote.rest;

import io.micronaut.core.annotation.NonNull;
import io.micronaut.core.annotation.Nullable;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.annotation.Controller;
import lombok.extern.slf4j.Slf4j;
import org.fiware.quote.api.QuoteApi;
import org.fiware.quote.model.QuoteCreateVO;
import org.fiware.quote.model.QuoteUpdateVO;
import org.fiware.quote.model.QuoteVO;
import org.fiware.tmforum.accesspolicy.ContractPolicyCheck;
import org.fiware.tmforum.common.exception.TmForumException;
import org.fiware.tmforum.common.exception.TmForumExceptionReason;
import org.fiware.tmforum.common.mapping.IdHelper;
import org.fiware.tmforum.common.notification.TMForumEventHandler;
import org.fiware.tmforum.common.querying.QueryParser;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.common.rest.AbstractApiController;
import org.fiware.tmforum.common.validation.ReferenceValidationService;
import org.fiware.tmforum.common.validation.ReferencedEntity;
import org.fiware.tmforum.product.*;
import org.fiware.tmforum.quote.TMForumMapper;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Clock;
import java.util.*;
import java.util.function.Function;

@Slf4j
@Controller("${api.quote.basepath:/}")
public class QuoteApiController extends AbstractApiController<Quote> implements QuoteApi {

	private final TMForumMapper tmForumMapper;
	private final Clock clock;
	// present only with access-policy.enabled
	private final Optional<ContractPolicyCheck> contractPolicyCheck;

	public QuoteApiController(QueryParser queryParser, ReferenceValidationService validationService,
							  EntityRepository productCatalogRepository, TMForumMapper tmForumMapper, Clock clock, TMForumEventHandler eventHandler,
							  Optional<ContractPolicyCheck> contractPolicyCheck) {
		super(queryParser, validationService, productCatalogRepository, eventHandler);
		this.tmForumMapper = tmForumMapper;
		this.clock = clock;
		this.contractPolicyCheck = contractPolicyCheck;
	}


	@Override
	public Mono<HttpResponse<QuoteVO>> createQuote(@NonNull QuoteCreateVO quoteCreateVO) {
		Quote quote = tmForumMapper.map(
				tmForumMapper.map(quoteCreateVO,
						IdHelper.toNgsiLd(UUID.randomUUID().toString(), Quote.TYPE_QUOTE)));
		quote.setQuoteDate(clock.instant());
		quote.setState(QuoteState.IN_PROGRESS);

		if (quote.getQuoteItem() == null || quote.getQuoteItem().isEmpty()) {
			throw new TmForumException("Quotes need at least one QuoteItem.", TmForumExceptionReason.INVALID_DATA);
		}

		// chained outside getCheckingMono, whose onErrorMap would turn the 403 into a 400
		Function<Collection<URI>, Mono<Void>> contractCheck = getContractCheck(quote);
		return create(getCheckingMono(quote).flatMap(checked ->
						contractCheck.apply(getOfferingIds(quote.getQuoteItem())).thenReturn(checked)), Quote.class)
				.map(tmForumMapper::map)
				.map(HttpResponse::created);
	}

	// built on the request thread, where the check reads the subject; a denial answers 403 through common's
	// ContractPolicyDeniedExceptionHandler
	private Function<Collection<URI>, Mono<Void>> getContractCheck(Quote quote) {
		return contractPolicyCheck
				.map(check -> check.contractCheckFor(ProductOffering.class, Quote.TYPE_QUOTE, quote.getId(),
						tmForumMapper.map(quote)))
				.orElse(ids -> Mono.empty());
	}

	/**
	 * The offerings a patch adds. A patch resends every item, and one already on the quote was decided when it was
	 * added; deciding it again for whoever patches would lock e.g. the provider out of answering the quote.
	 */
	private List<URI> getAddedOfferingIds(Quote patch, Quote stored) {
		Set<URI> present = new HashSet<>(getOfferingIds(stored.getQuoteItem()));
		return getOfferingIds(patch.getQuoteItem()).stream().filter(id -> !present.contains(id)).toList();
	}

	/**
	 * The offerings of the items and their nested items, referenced directly or inline on the product; the inline one
	 * is not reference-checked, so the contract check must see it.
	 */
	private List<URI> getOfferingIds(List<QuoteItem> quoteItems) {
		List<URI> offeringIds = new ArrayList<>();
		Optional.ofNullable(quoteItems).orElse(List.of()).forEach(item -> {
			Optional.ofNullable(item.getProductOffering()).map(ReferencedEntity::getEntityId).ifPresent(offeringIds::add);
			Optional.ofNullable(item.getProduct()).map(ProductRefOrValue::getProductOffering)
					.map(ProductOfferingRef::getEntityId).ifPresent(offeringIds::add);
			offeringIds.addAll(getOfferingIds(item.getQuoteItem()));
		});
		return offeringIds;
	}


	private Mono<Quote> getCheckingMono(Quote quote) {
		List<List<? extends ReferencedEntity>> references = new ArrayList<>();
		references.add(quote.getAgreement());
		references.add(quote.getBillingAccount());
		references.add(quote.getProductOfferingQualification());
		references.add(quote.getRelatedParty());

		if (quote.getAuthorization() != null && !quote.getAuthorization().isEmpty()) {
			references.add(quote.getAuthorization()
					.stream()
					.map(Authorization::getApprover)
					.filter(Objects::nonNull)
					.flatMap(List::stream)
					.toList());
		}
		Optional.ofNullable(quote.getQuoteItem()).orElse(List.of())
				.stream()
				.map(this::getReferencesForQuoteItem).forEach(references::addAll);

		Optional.ofNullable(quote.getQuoteTotalPrice()).map(this::getReferencesForQuotePrice).ifPresent(references::addAll);

		return getCheckingMono(quote, references)
				.onErrorMap(throwable ->
						new TmForumException(
								String.format("Was not able to create quote %s", quote.getId()),
								throwable,
								TmForumExceptionReason.INVALID_RELATIONSHIP));
	}

	private List<List<? extends ReferencedEntity>> getReferencesForQuotePrice(List<QuotePrice> quotePrice) {
		List<List<? extends ReferencedEntity>> references = new ArrayList<>();

		quotePrice
				.forEach(qip -> {
					Optional.ofNullable(qip.getProductOfferingPrice()).map(List::of).ifPresent(references::add);
					if (qip.getPriceAlteration() != null) {
						references.add(qip.getPriceAlteration()
								.stream()
								.map(PriceAlteration::getProductOfferingPrice)
								.filter(Objects::nonNull)
								.toList());
					}
				});
		return references;
	}

	private List<List<? extends ReferencedEntity>> getReferencesForQuoteItem(QuoteItem quoteItem) {
		List<List<? extends ReferencedEntity>> references = new ArrayList<>();

		Optional.ofNullable(quoteItem.getAppointment()).ifPresent(references::add);
		Optional.ofNullable(quoteItem.getRelatedParty()).ifPresent(references::add);
		Optional.ofNullable(quoteItem.getProductOffering()).map(List::of).ifPresent(references::add);
		Optional.ofNullable(quoteItem.getProductOfferingQualificationItem()).map(List::of).ifPresent(references::add);
		if (quoteItem.getQuoteItem() != null) {
			quoteItem.getQuoteItem().stream().map(this::getReferencesForQuoteItem).forEach(references::addAll);
		}
		if (quoteItem.getQuoteItemAuthorization() != null) {
			quoteItem.getQuoteItemAuthorization().stream()
					.map(Authorization::getApprover)
					.filter(Objects::nonNull)
					.forEach(references::add);
		}

		Optional.ofNullable(quoteItem.getQuoteItemPrice()).map(this::getReferencesForQuotePrice).ifPresent(references::addAll);

		return references;
	}

	@Override
	public Mono<HttpResponse<Object>> deleteQuote(@NonNull String id) {
		return delete(id, Quote.class);
	}

	@Override
	public Mono<HttpResponse<List<QuoteVO>>> listQuote(@Nullable String fields, @Nullable Integer offset, @Nullable Integer limit) {
		return list(offset, limit, Quote.TYPE_QUOTE, Quote.class)
				.map(quoteStream -> quoteStream
						.map(tmForumMapper::map)
						.toList())
				.switchIfEmpty(Mono.just(List.of()))
				.map(HttpResponse::ok);
	}

	@Override
	public Mono<HttpResponse<QuoteVO>> patchQuote(@NonNull String id, @NonNull QuoteUpdateVO quoteUpdateVO) {
		// non-ngsi-ld ids cannot exist.
		if (!IdHelper.isNgsiLdId(id)) {
			throw new TmForumException("Did not receive a valid id, such quote cannot exist.",
					TmForumExceptionReason.NOT_FOUND);
		}

		Quote quote = tmForumMapper.map(quoteUpdateVO, id);

		// the list is not allowed to be emptied
		if (Optional.ofNullable(quote.getQuoteItem()).map(List::isEmpty).orElse(false)) {
			quote.setQuoteItem(null);
		}

		Function<Collection<URI>, Mono<Void>> contractCheck = getContractCheck(quote);
		return patch(id, quote, stored -> getCheckingMono(quote).flatMap(checked ->
						contractCheck.apply(getAddedOfferingIds(quote, stored)).thenReturn(checked)), Quote.class)
				.map(tmForumMapper::map)
				.map(HttpResponse::ok);
	}

	@Override
	public Mono<HttpResponse<QuoteVO>> retrieveQuote(@NonNull String id,
													 @Nullable String fields) {
		return retrieve(id, Quote.class)
				.switchIfEmpty(Mono.error(new TmForumException("No such quote exists.",
						TmForumExceptionReason.NOT_FOUND)))
				.map(tmForumMapper::map)
				.map(HttpResponse::ok);
	}
}

