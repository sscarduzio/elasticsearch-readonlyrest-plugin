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
package tech.beshu.ror.accesscontrol.matchers

import cats.Show
import tech.beshu.ror.accesscontrol.domain.CaseSensitivity
import tech.beshu.ror.syntax.*

trait PatternsMatcher[A] {
  type Conversion[B] = Function1[B, A]

  def caseSensitivity: CaseSensitivity
  def valueKind: PatternsMatcher.Matchable.ValueKind
  def patterns: Iterable[String]

  def `match`[B <: A](value: B): Boolean

  def `match`[B: Conversion](value: B): Boolean

  def filter[B <: A](items: IterableOnce[B]): Set[B]

  def filter[B: Conversion](items: IterableOnce[B]): Set[B]

  def contains(str: String): Boolean
}

object PatternsMatcher {

  object Conversion {
    def from[B, A](func: B => A): PatternsMatcher[A]#Conversion[B] = (a: B) => func(a)
  }

  def create[T: Matchable](values: Iterable[T]): PatternsMatcher[T] =
    new GlobPatternsMatcher[T](values)

  // A String matcher with the case sensitivity and the value kind of `like`
  def createLike(patterns: Iterable[String], like: PatternsMatcher[?]): PatternsMatcher[String] =
    create(patterns)(
      using Matchable.forStrings(like.caseSensitivity, like.valueKind)
    )

  trait Matchable[T] extends Show[T] {
    def caseSensitivity: CaseSensitivity
    def valueKind: Matchable.ValueKind
  }

  object Matchable {

    def apply[A](
        implicit instance: Matchable[A]
    ): Matchable[A] = instance

    // What a matched value is. It decides if `?` in a pattern matches a `*` in the value.
    enum ValueKind {
      // A plain value, e.g. a header value or a user name: `?` matches any one character, `*` too
      case LiteralValue
      // A name that ES can expand as a pattern: `?` does not match `*`, so a match covers each expansion
      case NamePattern
    }

    def literal[A](f: A => String, aCaseSensitivity: CaseSensitivity = CaseSensitivity.Enabled): Matchable[A] =
      instance(f, aCaseSensitivity, ValueKind.LiteralValue)

    def namePattern[A](f: A => String, aCaseSensitivity: CaseSensitivity = CaseSensitivity.Enabled): Matchable[A] =
      instance(f, aCaseSensitivity, ValueKind.NamePattern)

    private def instance[A](f: A => String, aCaseSensitivity: CaseSensitivity, aValueKind: ValueKind): Matchable[A] =
      new Matchable[A] {
        override def show(t: A): String = f(t)

        override def caseSensitivity: CaseSensitivity = aCaseSensitivity

        override def valueKind: ValueKind = aValueKind
      }

    private[matchers] def forStrings(caseSensitivity: CaseSensitivity, valueKind: ValueKind): Matchable[String] =
      instance(identity, caseSensitivity, valueKind)

    val caseSensitiveStringMatchable: Matchable[String] = Matchable.literal(identity, CaseSensitivity.Enabled)
    val caseInsensitiveStringMatchable: Matchable[String] = Matchable.literal(identity, CaseSensitivity.Disabled)
  }

}
