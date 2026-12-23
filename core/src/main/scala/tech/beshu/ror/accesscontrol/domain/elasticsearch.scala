/*
 *    This file is part of ReadonlyREST.
 *
 *    ReadonlyREST is free software: you can redistribute it and/or modify
 *    it under the terms of the GNU General Public License as published by
 *    the Free Software Foundation, either version 3 of the License, or
 *    (at your option) any later version.
 *
 *    ReadonlyREST is distributed in the hope that it will be useful,
 *    but WITHOUT ANY WARRANTY; without even the implied warranty of
 *    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *    GNU General Public License for more details.
 *
 *    You should have received a copy of the GNU General Public License
 *    along with ReadonlyREST.  If not, see http://www.gnu.org/licenses/
 */
package tech.beshu.ror.accesscontrol.domain

import cats.Eq
import cats.data.NonEmptyList
import cats.implicits.*
import cats.kernel.Monoid
import enumeratum.*
import eu.timepit.refined.api.Refined
import eu.timepit.refined.auto.autoUnwrap
import eu.timepit.refined.types.string.NonEmptyString
import tech.beshu.ror.accesscontrol.domain.ClusterIndexName.Remote.ClusterName
import tech.beshu.ror.accesscontrol.domain.FieldLevelSecurity.FieldsRestrictions.DocumentField
import tech.beshu.ror.accesscontrol.domain.FieldLevelSecurity.RequestFieldsUsage.UsedField.SpecificField
import tech.beshu.ror.accesscontrol.matchers.PatternsMatcher.Matchable
import tech.beshu.ror.accesscontrol.matchers.WildcardPattern
import tech.beshu.ror.accesscontrol.matchers.WildcardPattern.QuestionMark
import tech.beshu.ror.syntax.*
import tech.beshu.ror.utils.uniquelist.UniqueNonEmptyList

import scala.util.Random

sealed trait Action {
  def value: String
}

object Action {
  final case class EsAction(override val value: String) extends Action with EagerHashCode

  object EsAction {
    val fieldCapsAction: Action = EsAction("indices:data/read/field_caps")
    val getSettingsAction: Action = EsAction("indices:monitor/settings/get")
    val monitorStateAction: Action = EsAction("cluster:monitor/state")
    val restoreSnapshotAction: Action = EsAction("cluster:admin/snapshot/restore")
    val globalCheckpointSyncAction: Action = EsAction("indices:admin/seq_no/global_checkpoint_sync")
    val termsEnumAction: Action = EsAction("indices:data/read/xpack/termsenum/list")
  }

  sealed abstract class RorAction(override val value: String) extends Action with EnumEntry

  object RorAction extends Enum[RorAction] {

    sealed abstract class RoRorAction(override val value: String) extends RorAction(value)
    sealed abstract class RwRorAction(override val value: String) extends RorAction(value)
    sealed abstract class AdminRorAction(override val value: String) extends RorAction(value)

    case object RorUserMetadataAction extends RoRorAction("cluster:internal_ror/user_metadata/get")
    case object RorMainSettingsAction extends AdminRorAction("cluster:internal_ror/config/manage")
    case object RorTestSettingsAction extends AdminRorAction("cluster:internal_ror/testconfig/manage")
    case object RorAuthMockAction extends AdminRorAction("cluster:internal_ror/authmock/manage")
    case object RorAuditEventAction extends RwRorAction("cluster:internal_ror/audit_event/put")
    case object RorRefreshSettingsAction extends AdminRorAction("cluster:internal_ror/config/refreshsettings")

    def fromString(value: String): Option[Action] = {
      rorActionFrom(value)
        .orElse(rorActionByOutdatedName.get(value))
        .orElse(patternMatchingOutdatedRorActionName(value))
    }

    override val values: IndexedSeq[RorAction] = findValues

    val readOnlyActions: Set[RoRorAction] = values.collect { case action: RoRorAction => action }.toCovariantSet
    val writeActions: Set[RwRorAction] = values.collect { case action: RwRorAction => action }.toCovariantSet
    val adminActions: Set[AdminRorAction] = values.collect { case action: AdminRorAction => action }.toCovariantSet

    private def rorActionFrom(value: String): Option[RorAction] = value match {
      case RorUserMetadataAction.`value`    => RorUserMetadataAction.some
      case RorMainSettingsAction.`value`    => RorMainSettingsAction.some
      case RorTestSettingsAction.`value`    => RorTestSettingsAction.some
      case RorAuthMockAction.`value`        => RorAuthMockAction.some
      case RorAuditEventAction.`value`      => RorAuditEventAction.some
      case RorRefreshSettingsAction.`value` => RorRefreshSettingsAction.some
      case _                                => None
    }

    private val rorActionByOutdatedName: Map[String, RorAction] = Map(
      "cluster:ror/user_metadata/get" -> RorUserMetadataAction,
      "cluster:ror/config/manage" -> RorMainSettingsAction,
      "cluster:ror/testconfig/manage" -> RorTestSettingsAction,
      "cluster:ror/authmock/manage" -> RorAuthMockAction,
      "cluster:ror/audit_event/put" -> RorAuditEventAction,
      "cluster:ror/config/refreshsettings" -> RorRefreshSettingsAction
    )

    private def patternMatchingOutdatedRorActionName(possiblePattern: String): Option[EsAction] = {
      Option(possiblePattern)
        .filter(_.contains("*"))
        .filter(_.startsWith("cluster:r"))
        .filter { pattern =>
          val prefix = pattern.takeWhile(_ == '*')
          rorActionByOutdatedName.keys.exists(_.startsWith(prefix)) // does any of the old names match pattern
        }
        .map { value =>
          EsAction(value.stripPrefix("cluster:").prependedAll("cluster:internal_"))
        }
    }

  }

  def apply(value: String): Action = {
    RorAction
      .fromString(value)
      .getOrElse(EsAction(value))
  }

  def isInternal(actionString: String): Boolean =
    actionString.startsWith("internal:") ||
      // This operation is called by the TransportReplicationAction (optionally, controlled by syncGlobalCheckpointAfterOperation toggle).
      // When called, it is executed directly in the calling thread's context, which means that it would go through ACL.
      // It would have to be explicitly added to the list of allowed actions in order to work.
      // It is treated as an internal action instead, so it does not have to be manually added to ACL rules.
      //
      // It can be considered as a bug, or at least a discrepancy, in ES logic:
      //   - in a similar situation, the 'retention_lease_background_sync' action is explicitly wrapped in empty system context
      //   - which means that action is treated correctly by default
      //   - 'indices:admin/seq_no/global_checkpoint_sync' should be likely treated the same, but it is not, so we have to handle it here
      actionString == EsAction.globalCheckpointSyncAction.value

  def isMonitorState(actionString: String): Boolean = actionString == EsAction.monitorStateAction.value
  def isXpackSecurity(actionString: String): Boolean = actionString.startsWith("cluster:admin/xpack/security/")
  def isRollupAction(actionString: String): Boolean = actionString.startsWith("cluster:admin/xpack/rollup/")

  implicit class ActionOps(val action: Action) extends AnyVal {

    def isRorAction: Boolean = action match {
      case _: EsAction  => false
      case _: RorAction => true
    }

    def isXpackSecurityAction: Boolean =
      Action.isXpackSecurity(action.value)

    def isFieldCapsAction: Boolean =
      action == EsAction.fieldCapsAction

    def isRollupAction: Boolean =
      Action.isRollupAction(action.value)

    def isGetSettingsAction: Boolean =
      action == EsAction.getSettingsAction

    def isInternal: Boolean =
      Action.isInternal(action.value)
  }

  implicit val eqAction: Eq[Action] = Eq.fromUniversalEquals
  implicit val matchableAction: Matchable[Action] = Matchable.literal(_.value)
}

final case class DocumentId(value: String) extends AnyVal

final case class DocumentWithIndex(index: ClusterIndexName, documentId: DocumentId)

sealed trait RepositoryName

object RepositoryName {
  final case class Full private (value: NonEmptyString) extends RepositoryName with EagerHashCode

  object Full {
    def fromNes(value: NonEmptyString): Full = Full(value)
  }

  final case class Pattern private (value: NonEmptyString) extends RepositoryName with EagerHashCode

  object Pattern {
    def fromNes(value: NonEmptyString): Pattern = Pattern(value)
  }

  case object All extends RepositoryName
  case object Wildcard extends RepositoryName

  def all: RepositoryName = All

  def wildcard: RepositoryName = Wildcard

  def from(value: String): Option[RepositoryName] = {
    NonEmptyString.unapply(value).map {
      case Refined("_all")      => All
      case Refined("*")         => Wildcard
      case v if v.contains("*") => Pattern.fromNes(NonEmptyString.unsafeFrom(v))
      case v                    => Full.fromNes(NonEmptyString.unsafeFrom(v))
    }
  }

  def toString(snapshotName: RepositoryName): String = snapshotName match {
    case Full(name)           => name.value
    case Pattern(namePattern) => namePattern.value
    case All                  => "_all"
    case Wildcard             => "*"
  }

  implicit val eqRepository: Eq[RepositoryName] = Eq.fromUniversalEquals

  implicit val matchableRepositoryName: Matchable[RepositoryName] = Matchable.namePattern {
    case Full(name)           => name.value
    case Pattern(namePattern) => namePattern.value
    case All                  => "*"
    case Wildcard             => "*"
  }

  implicit class OrWildcardWhenEmpty(val repositories: Set[RepositoryName]) extends AnyVal {

    def orWildcardWhenEmpty: Set[RepositoryName] =
      if (repositories.nonEmpty) repositories
      else Set(RepositoryName.all)

  }

}

sealed trait SnapshotName

object SnapshotName {
  final case class Full private (value: NonEmptyString) extends SnapshotName with EagerHashCode

  object Full {
    def fromNes(value: NonEmptyString): Full = Full(value)
  }

  final case class Pattern private (value: NonEmptyString) extends SnapshotName with EagerHashCode

  object Pattern {
    def fromNes(value: NonEmptyString): Pattern = Pattern(value)
  }

  case object All extends SnapshotName
  case object Wildcard extends SnapshotName

  def all: SnapshotName = SnapshotName.All

  def wildcard: SnapshotName = SnapshotName.Wildcard

  def from(value: String): Option[SnapshotName] = {
    NonEmptyString.unapply(value).map {
      case Refined("_all")      => All
      case Refined("*")         => Wildcard
      case v if v.contains("*") => Pattern.fromNes(NonEmptyString.unsafeFrom(v))
      case v                    => Full.fromNes(NonEmptyString.unsafeFrom(v))
    }
  }

  def toString(snapshotName: SnapshotName): String = snapshotName match {
    case Full(name)           => name.value
    case Pattern(namePattern) => namePattern.value
    case All                  => "_all"
    case Wildcard             => "*"
  }

  implicit val eqSnapshotName: Eq[SnapshotName] = Eq.fromUniversalEquals

  implicit val matchableSnapshotName: Matchable[SnapshotName] = Matchable.namePattern {
    case Full(name)           => name.value
    case Pattern(namePattern) => namePattern.value
    case All                  => "*"
    case Wildcard             => "*"
  }

  implicit class OrWildcardWhenEmpty(val snapshots: Set[SnapshotName]) extends AnyVal {

    def orWildcardWhenEmpty: Set[SnapshotName] =
      if (snapshots.nonEmpty) snapshots
      else Set(SnapshotName.all)

  }

}

sealed trait DataStreamName

object DataStreamName {
  final case class Full private (value: NonEmptyString) extends DataStreamName with EagerHashCode

  object Full {

    def fromString(value: String): Option[DataStreamName.Full] = {
      NonEmptyString.unapply(value).map(fromNes)
    }

    def fromNes(value: NonEmptyString): DataStreamName.Full = {
      DataStreamName.Full(value)
    }

  }

  final case class Pattern private (value: NonEmptyString) extends DataStreamName with EagerHashCode

  object Pattern {
    def fromNes(value: NonEmptyString): Pattern = Pattern(value)
  }

  case object All extends DataStreamName
  case object Wildcard extends DataStreamName

  def all: DataStreamName = DataStreamName.All

  def wildcard: DataStreamName = DataStreamName.Wildcard

  def fromString(value: String): Option[DataStreamName] = {
    NonEmptyString.unapply(value).map {
      case Refined("_all")      => All
      case Refined("*")         => Wildcard
      case v if v.contains("*") => Pattern.fromNes(NonEmptyString.unsafeFrom(v))
      case v                    => Full.fromNes(NonEmptyString.unsafeFrom(v))
    }
  }

  implicit val eqDataStreamName: Eq[DataStreamName] = Eq.fromUniversalEquals

  implicit val matchableDataStreamName: Matchable[DataStreamName] = Matchable.namePattern {
    case Full(name)           => name.value
    case Pattern(namePattern) => namePattern.value
    case All                  => "*"
    case Wildcard             => "*"
  }

  implicit class Stringify(val dataStreamName: DataStreamName) extends AnyVal {

    def stringify: String = dataStreamName match {
      case Full(name)           => name.value
      case Pattern(namePattern) => namePattern.value
      case All                  => "_all"
      case Wildcard             => "*"
    }

  }

  implicit class OrWildcardWhenEmpty(val dataSteams: Set[DataStreamName]) extends AnyVal {

    def orWildcardWhenEmpty: Set[DataStreamName] =
      if (dataSteams.nonEmpty) dataSteams
      else Set(DataStreamName.all)

  }

  final case class FullLocalDataStreamWithAliases(
      dataStreamName: DataStreamName.Full,
      aliasesNames: Set[DataStreamName.Full],
      backingIndices: Set[IndexName.Full]
  ) {
    val attribute: IndexAttribute = IndexAttribute.Opened // data streams cannot be closed
    val dataStream: ClusterIndexName.Local = toLocalIndex(dataStreamName)
    val aliases: Set[ClusterIndexName.Local] = Set.mapFrom(aliasesNames)(toLocalIndex)
    val indices: Set[ClusterIndexName.Local] = Set.mapFrom(backingIndices)(ClusterIndexName.Local.apply)

    val all: Set[ClusterIndexName.Local] = Set.sized[ClusterIndexName.Local](aliases.size + indices.size + 1) { b =>
      b += dataStream
      aliases.foreach(b += _)
      indices.foreach(b += _)
    }

    private def toLocalIndex(ds: DataStreamName.Full): ClusterIndexName.Local =
      ClusterIndexName.Local(IndexName.Full(ds.value))
  }

  final case class FullRemoteDataStreamWithAliases(
      clusterName: ClusterName.Full,
      dataStreamName: DataStreamName.Full,
      aliasesNames: Set[DataStreamName.Full],
      backingIndices: Set[IndexName.Full]
  ) {
    val attribute: IndexAttribute = IndexAttribute.Opened // data streams cannot be closed
    val dataStream: ClusterIndexName.Remote = toRemoteIndex(dataStreamName)
    val aliases: Set[ClusterIndexName.Remote] = Set.mapFrom(aliasesNames)(toRemoteIndex)
    val indices: Set[ClusterIndexName.Remote] = Set.mapFrom(backingIndices)(ClusterIndexName.Remote(_, clusterName))

    val all: Set[ClusterIndexName.Remote] = Set.sized[ClusterIndexName.Remote](aliases.size + indices.size + 1) { b =>
      b += dataStream
      aliases.foreach(b += _)
      indices.foreach(b += _)
    }

    private def toRemoteIndex(ds: DataStreamName.Full): ClusterIndexName.Remote =
      ClusterIndexName.Remote(IndexName.Full(ds.value), clusterName)
  }

}

object ResponseFieldsFiltering {

  final case class ResponseFieldsRestrictions(responseFields: UniqueNonEmptyList[ResponseField], mode: AccessMode)

  final case class ResponseField(value: NonEmptyString)

  sealed trait AccessMode

  object AccessMode {
    case object Whitelist extends AccessMode
    case object Blacklist extends AccessMode
  }

}

sealed trait DocumentAccessibility

object DocumentAccessibility {
  case object Accessible extends DocumentAccessibility
  case object Inaccessible extends DocumentAccessibility
}

final case class FieldLevelSecurity(
    restrictions: FieldLevelSecurity.FieldsRestrictions,
    strategy: FieldLevelSecurity.Strategy
)

object FieldLevelSecurity {

  final case class FieldsRestrictions(
      documentFields: UniqueNonEmptyList[DocumentField],
      mode: FieldsRestrictions.AccessMode
  )

  object FieldsRestrictions {

    final case class DocumentField(value: NonEmptyString) {
      // ES `_source` filtering treats `?` literally, so `?` is not a wildcard here.
      private[ror] lazy val fieldPartPatterns: List[WildcardPattern] =
        value.value.split("\\.").toList.map(WildcardPattern(_, QuestionMark.PlainChar))
    }

    sealed trait AccessMode

    object AccessMode {
      case object Whitelist extends AccessMode
      case object Blacklist extends AccessMode
    }

  }

  sealed trait Strategy

  object Strategy {
    case object FlsAtLuceneLevelApproach extends Strategy
    sealed trait BasedOnBlockContextOnly extends Strategy

    object BasedOnBlockContextOnly {
      case object EverythingAllowed extends BasedOnBlockContextOnly
      final case class NotAllowedFieldsUsed(fields: NonEmptyList[SpecificField]) extends BasedOnBlockContextOnly
    }

  }

  sealed trait RequestFieldsUsage

  object RequestFieldsUsage {

    case object CannotExtractFields extends RequestFieldsUsage
    case object NotUsingFields extends RequestFieldsUsage
    final case class UsingFields(usedFields: NonEmptyList[UsedField]) extends RequestFieldsUsage

    sealed trait UsedField {
      def value: String
    }

    object UsedField {

      final case class SpecificField private (value: String) extends UsedField

      object SpecificField {
        def fromString(value: String): SpecificField = SpecificField(value)

        implicit class Ops(val specificField: SpecificField) extends AnyVal {
          def obfuscate: ObfuscatedRandomField = ObfuscatedRandomField(specificField)
        }

      }

      final case class FieldWithWildcard private (value: String) extends UsedField

      object FieldWithWildcard {
        def fromString(value: String): FieldWithWildcard = FieldWithWildcard(value)
      }

      def apply(value: String): UsedField = {
        if (hasWildcard(value))
          FieldWithWildcard.fromString(value)
        else
          SpecificField.fromString(value)
      }

      private def hasWildcard(fieldName: String): Boolean = fieldName.contains("*")
    }

    final case class ObfuscatedRandomField(value: String) extends AnyVal

    object ObfuscatedRandomField {

      def apply(from: SpecificField): ObfuscatedRandomField = {
        new ObfuscatedRandomField(s"${from.value}_ROR_${Random.alphanumeric.take(10).mkString("")}")
      }

    }

    implicit val monoidInstance: Monoid[RequestFieldsUsage] = Monoid.instance(
      NotUsingFields,
      {
        case (CannotExtractFields, _)                              => CannotExtractFields
        case (_, CannotExtractFields)                              => CannotExtractFields
        case (other, NotUsingFields)                               => other
        case (NotUsingFields, other)                               => other
        case (UsingFields(firstFields), UsingFields(secondFields)) => UsingFields(firstFields ::: secondFields)
      }
    )

  }

}

final case class Filter(value: NonEmptyString)

final case class Type(value: String) extends AnyVal
