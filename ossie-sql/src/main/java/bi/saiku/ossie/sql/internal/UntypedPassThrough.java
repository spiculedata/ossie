/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

/**
 * Marks an Ossie operator that returns its untyped ({@code ANY}) operand as a value of the same
 * warehouse type, such as a truncation of a time zone column's fractional seconds made when the
 * table is read. {@link UntypedColumnUses} allows such a call, and reads the warehouse type of its
 * result as that of the operand ({@link UntypedOperands#typeName}).
 */
interface UntypedPassThrough {}
