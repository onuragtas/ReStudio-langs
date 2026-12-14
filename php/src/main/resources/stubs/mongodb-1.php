<?php

// The functions that version 2.0 of the PHP extension "mongodb" removed. The language servers know only version 2.

namespace MongoDB\BSON;

/**
 * Returns the BSON of a JSON text.
 *
 * @deprecated Version 2.0 of the extension removed it. Use Document::fromJSON().
 */
function fromJSON(string $json): string {}

/**
 * Returns the BSON of a PHP array or object.
 *
 * @param array|object $value
 * @deprecated Version 2.0 of the extension removed it. Use Document::fromPHP().
 */
function fromPHP($value): string {}

/**
 * Returns the Canonical Extended JSON of a BSON string.
 *
 * @deprecated Version 2.0 of the extension removed it. Use Document::toCanonicalExtendedJSON().
 */
function toCanonicalExtendedJSON(string $bson): string {}

/**
 * Returns the Relaxed Extended JSON of a BSON string.
 *
 * @deprecated Version 2.0 of the extension removed it. Use Document::toRelaxedExtendedJSON().
 */
function toRelaxedExtendedJSON(string $bson): string {}

/**
 * Returns the legacy Extended JSON of a BSON string.
 *
 * @deprecated Version 2.0 of the extension removed it. Use Document::toCanonicalExtendedJSON() or
 * Document::toRelaxedExtendedJSON().
 */
function toJSON(string $bson): string {}

/**
 * Returns the PHP value of a BSON string.
 *
 * @return array|object
 * @deprecated Version 2.0 of the extension removed it. Use Document::fromBSON() and Document::toPHP().
 */
function toPHP(string $bson, array $typeMap = []) {}
