package org.fiware.tmforum.accesspolicy;

import io.micronaut.context.annotation.Requires;
import io.micronaut.core.propagation.PropagatedContext;
import io.micronaut.core.type.Argument;
import io.micronaut.http.context.ServerHttpRequestContext;
import io.micronaut.json.JsonMapper;
import jakarta.inject.Singleton;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Renders a governed entity into the map sent as {@code resource.entity}: its view's TMF object through the HTTP
 * codec's {@link JsonMapper}, always whole, whatever {@code fields} the current request carries.
 */
@Slf4j
@Singleton
@Requires(property = AccessPolicyProperties.ENABLED_PROPERTY, value = "true")
public class PolicyResourceRenderer {

	static final String NO_RESOURCE_VIEW = "no policy resource view for ";
	static final String ENTITY_NOT_RENDERABLE = "entity not renderable: ";
	private static final String RENDERED_NULL = "the view rendered null";
	private static final Argument<Map<String, Object>> ENTITY_MAP = Argument.mapOf(String.class, Object.class);

	private final JsonMapper jsonMapper;
	private final PolicyResourceViews views;
	private final Set<Class<?>> warnedTypes = ConcurrentHashMap.newKeySet();

	public PolicyResourceRenderer(JsonMapper jsonMapper, PolicyResourceViews views) {
		this.jsonMapper = jsonMapper;
		this.views = views;
	}

	/** The entity map; throws {@link EntityUnrenderableException} when there is no view or rendering fails. */
	public Map<String, Object> render(Object entity) {
		Class<?> type = entity.getClass();
		Optional<PolicyResourceView<?>> view = views.find(type);
		if (view.isEmpty()) {
			if (warnedTypes.add(type)) {
				log.warn("A governed read of {} is denied: no policy resource view renders it.", type.getName());
			}
			throw new EntityUnrenderableException(NO_RESOURCE_VIEW + type.getName());
		}
		return toMap(() -> view(view.get(), entity));
	}

	/** A TMF object the caller already holds, serialized as {@link #render} does; same failure contract. */
	public Map<String, Object> renderTmf(Object tmfObject) {
		return toMap(() -> tmfObject);
	}

	private Map<String, Object> toMap(Supplier<Object> tmfObject) {
		// FieldCleaningSerializer cuts any VO to the current request's fields, which must never choose what the PDP sees
		Map<String, Object> rendered;
		try (PropagatedContext.Scope ignored = withoutRequest().propagate()) {
			rendered = jsonMapper.readValue(jsonMapper.writeValueAsBytes(tmfObject.get()), ENTITY_MAP);
		} catch (IOException | RuntimeException e) {
			throw new EntityUnrenderableException(ENTITY_NOT_RENDERABLE + e, e);
		}
		if (rendered == null) {
			throw new EntityUnrenderableException(ENTITY_NOT_RENDERABLE + RENDERED_NULL);
		}
		return rendered;
	}

	private static <T> Object view(PolicyResourceView<T> view, Object entity) {
		return view.view(view.viewedType().cast(entity));
	}

	private static PropagatedContext withoutRequest() {
		PropagatedContext context = PropagatedContext.getOrEmpty();
		for (ServerHttpRequestContext request : context.findAll(ServerHttpRequestContext.class).toList()) {
			context = context.minus(request);
		}
		return context;
	}
}
