package org.fiware.tmforum.accesspolicy;

/**
 * Renders a governed domain entity as the TMF resource the PDP sees. Implemented in the API module serving the type,
 * where its mapper and VOs are visible; subclasses of {@link #viewedType()} render through this view too.
 */
public interface PolicyResourceView<T> {

	/** The domain type this view renders. */
	Class<T> viewedType();

	/** The TMF object {@code GET} returns for {@code entity}, before JSON serialization. */
	Object view(T entity);
}
