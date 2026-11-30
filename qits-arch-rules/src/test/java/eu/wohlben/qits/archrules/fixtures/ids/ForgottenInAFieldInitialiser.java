package eu.wohlben.qits.archrules.fixtures.ids;

import java.util.UUID;

/**
 * A field initialiser cannot carry the annotation: the instance one runs in the constructor, the
 * static one in the static initialiser, and both are undeclared.
 */
public class ForgottenInAFieldInitialiser {

  static final UUID INSTANCE = UUID.randomUUID();

  final String id = UUID.randomUUID().toString();
}
