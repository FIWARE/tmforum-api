package org.fiware.tmforum.accesspolicy;

/** A direct reference from one governed entity to an entity it is composed of, whose policies it inherits. */
public record ComposedReference(String id, Class<?> type) {
}
