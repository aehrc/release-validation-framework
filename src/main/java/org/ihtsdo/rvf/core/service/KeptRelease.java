package org.ihtsdo.rvf.core.service;

/**
 * One kept release, with what is known about the bytes behind its name.
 *
 * <p>A name alone does not say which package it is. Two different zips can be
 * kept under the same filename, one after the other, and a caller deciding
 * whether to upload again needs to know which one is there now. The checksum
 * answers that; the rest says where it came from.
 *
 * @param name         the name to pass as {@code previousRelease}, as {@code GET /releases} lists it
 * @param sha256       lowercase hex SHA-256 of the stored package, or null when not known yet:
 *                     under the MySQL engine, or while a package that arrived another way is
 *                     still being hashed
 * @param sizeBytes    the package's size in bytes, or null when the checksum is not known
 * @param lastModified when the stored package was last written, ISO-8601 UTC, or null if the
 *                     store cannot say
 * @param keptAt       when it was kept through {@code POST /releases}, ISO-8601 UTC, or null if
 *                     it was not kept that way (or was kept before this was recorded)
 * @param keptBy       the authenticated user who kept it, or null as for {@code keptAt}
 */
public record KeptRelease(String name, String sha256, Long sizeBytes, String lastModified,
		String keptAt, String keptBy) {

	/** A release whose name is all that is known. */
	public static KeptRelease nameOnly(String name) {
		return new KeptRelease(name, null, null, null, null, null);
	}
}
