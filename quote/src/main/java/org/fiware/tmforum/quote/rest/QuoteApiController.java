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

	private static final OfferingReferences<QuoteItem> OFFERINGS = new OfferingReferences<>(
			QuoteItem::getProductOffering, QuoteItem::getProduct, QuoteItem::getQuoteItem);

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

		// chained outside getQuoteCheckingMono, whose onErrorMap would turn the 403 into a 400
		Function<Collection<URI>, Mono<Void>> contractCheck = getContractCheck(quote);
		return create(getQuoteCheckingMono(quote, contractOfferings(OFFERINGS.offeringsToValidate(quote.getQuoteItem())))
						.flatMap(checked -> contractCheck.apply(OFFERINGS.offeringIds(quote.getQuoteItem()))
								.thenReturn(checked)), Quote.class)
				.map(tmForumMapper::map)
				.map(HttpResponse::created);
	}

	// built on the request thread, where the check reads the subject; a denial answers 403 through common's
	// ContractPolicyDeniedExceptionHandler. Too many offerings in the body answer 400 here, before any read.
	private Function<Collection<URI>, Mono<Void>> getContractCheck(Quote quote) {
		contractPolicyCheck.ifPresent(check -> check.refuseExcessOfferings(ProductOffering.class,
				OFFERINGS.offeringIds(quote.getQuoteItem())));
		return contractPolicyCheck
				.map(check -> check.contractCheckFor(ProductOffering.class, Quote.TYPE_QUOTE, quote.getId(),
						tmForumMapper.map(quote)))
				.orElse(ids -> Mono.empty());
	}

	// validated only with the contract check, which skips an offering the caller may not see: unvalidated, a hidden
	// one would skip it too, where it now answers 400 like an unknown id (AP-9)
	private List<ReferencedEntity> contractOfferings(List<ReferencedEntity> offerings) {
		return contractPolicyCheck.isPresent() ? offerings : List.of();
	}

	private Mono<Quote> getQuoteCheckingMono(Quote quote, List<ReferencedEntity> contractOfferings) {
		List<List<? extends ReferencedEntity>> references = new ArrayList<>();
		references.add(contractOfferings);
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
		return patch(id, quote, stored -> getQuoteCheckingMono(quote, contractOfferings(
						OFFERINGS.offeringsToValidate(quote.getQuoteItem(), quote.getRelatedParty(), stored.getQuoteItem(),
								stored.getRelatedParty())))
						.flatMap(checked -> contractCheck.apply(
						OFFERINGS.offeringIdsToDecide(quote.getQuoteItem(), quote.getRelatedParty(),
								stored.getQuoteItem(), stored.getRelatedParty())).thenReturn(checked)),
				Quote.class)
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

