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
package tech.beshu.ror.tools.core.patches.internal.modifiers.bytecodeJars.actions

import better.files.File
import just.semver.SemVer
import org.objectweb.asm.*
import tech.beshu.ror.tools.core.patches.internal.modifiers.BytecodeJarModifier
import tech.beshu.ror.tools.core.utils.EsUtil.{es840, es850}

import java.io.InputStream

/*
  ROR keeps the owner of an API key in the `_ror` object of the API key metadata. The get and query API key actions
  show this object with the other metadata. A client can send this metadata back in an update, for example from the
  Kibana edit form. ES rejects metadata keys that start with `_` before ROR handles the request.

  This modifier makes the metadata validation of the update API key requests ignore the `_ror` key. The validation
  checks a copy of the metadata without this key. Thus the other keys that start with `_` stay forbidden. ROR removes
  the `_ror` object of the client from the request, and adds the stored `_ror` object. The create API key requests
  have a different validation, which this modifier does not change.
 */
private[patches] class ModifyUpdateApiKeyRequestClass private (esVersion: SemVer) extends BytecodeJarModifier {

  override def apply(jar: File): Unit = {
    updateApiKeyRequestClassFile().foreach { classFile =>
      modifyFileInJar(
        jar = jar,
        filePathString = classFile,
        processFileContent = metadataValidationIgnoringRorObject(classFile)
      )
    }
  }

  // ES 8.4 has only the update API key action. ES 8.5 adds the bulk update, and both requests extend a base class.
  // The cross-cluster API key update request extends the same base class.
  private def updateApiKeyRequestClassFile(): Option[String] = esVersion match {
    case v if v >= es850 => Some("org/elasticsearch/xpack/core/security/action/apikey/BaseUpdateApiKeyRequest.class")
    case v if v >= es840 => Some("org/elasticsearch/xpack/core/security/action/apikey/UpdateApiKeyRequest.class")
    case _               => None
  }

  private def metadataValidationIgnoringRorObject(classFile: String)(moduleInputStream: InputStream) = {
    val reader = new ClassReader(moduleInputStream)
    val writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS)
    val classVisitor = new EsClassVisitor(writer)
    reader.accept(classVisitor, 0)
    if (!classVisitor.metadataCheckModified) {
      throw new IllegalStateException(s"Cannot find the reserved metadata check in the validate method of $classFile")
    }
    writer.toByteArray
  }

  private class EsClassVisitor(writer: ClassWriter) extends ClassVisitor(Opcodes.ASM9, writer) {

    var metadataCheckModified: Boolean = false

    override def visitMethod(
        access: Int,
        name: String,
        descriptor: String,
        signature: String,
        exceptions: Array[String]
    ): MethodVisitor = {
      (name, descriptor) match {
        case ("validate", "()Lorg/elasticsearch/action/ActionRequestValidationException;") =>
          new ValidateMethodIgnoringRorObject(
            super.visitMethod(access, name, descriptor, signature, exceptions),
            () => metadataCheckModified = true
          )
        case _ =>
          super.visitMethod(access, name, descriptor, signature, exceptions)
      }
    }

  }

  private class ValidateMethodIgnoringRorObject(underlying: MethodVisitor, onModified: () => Unit)
      extends MethodVisitor(Opcodes.ASM9, underlying) {

    override def visitMethodInsn(
        opcode: Int,
        owner: String,
        name: String,
        descriptor: String,
        isInterface: Boolean
    ): Unit = {
      if (isReservedMetadataCheck(opcode, owner, name, descriptor)) {
        // The stack holds the metadata. It is replaced with a copy without the `_ror` key:
        // HashMap copy = new HashMap(); copy.putAll(metadata); copy.remove("_ror");
        underlying.visitTypeInsn(Opcodes.NEW, "java/util/HashMap")
        underlying.visitInsn(Opcodes.DUP)
        underlying.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/util/HashMap", "<init>", "()V", false)
        underlying.visitInsn(Opcodes.DUP_X1)
        underlying.visitInsn(Opcodes.SWAP)
        underlying.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/util/HashMap", "putAll", "(Ljava/util/Map;)V", false)
        underlying.visitInsn(Opcodes.DUP)
        underlying.visitLdcInsn("_ror")
        underlying.visitMethodInsn(
          Opcodes.INVOKEVIRTUAL,
          "java/util/HashMap",
          "remove",
          "(Ljava/lang/Object;)Ljava/lang/Object;",
          false
        )
        underlying.visitInsn(Opcodes.POP)
        onModified()
      }
      super.visitMethodInsn(opcode, owner, name, descriptor, isInterface)
    }

    private def isReservedMetadataCheck(opcode: Int, owner: String, name: String, descriptor: String) =
      opcode == Opcodes.INVOKESTATIC &&
        owner == "org/elasticsearch/xpack/core/security/support/MetadataUtils" &&
        name == "containsReservedMetadata" &&
        descriptor == "(Ljava/util/Map;)Z"

  }

}

object ModifyUpdateApiKeyRequestClass {
  def apply(esVersion: SemVer): ModifyUpdateApiKeyRequestClass = new ModifyUpdateApiKeyRequestClass(esVersion)
}
