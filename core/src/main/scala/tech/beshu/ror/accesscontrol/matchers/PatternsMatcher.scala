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
  def starInValue: PatternsMatcher.StarInValue
  def patterns: Iterable[String]

  def `match`[B <: A](value: B): Boolean

  def `match`[B: Conversion](value: B): Boolean

  def filter[B <: A](items: IterableOnce[B]): Set[B]

  def filter[B: Conversion](items: IterableOnce[B]): Set[B]

  def contains(str: String): Boolean
}

object PatternsMatcher {

  // What a `*` in a matched value means. It decides if `?` in a pattern matches that `*`.
  enum StarInValue {
    case Literal // a plain character, e.g. in a header value: `?` matches it
    case Wildcard // ES expands it, e.g. in an index name: `?` does not match it
  }

  object Conversion {
    def from[B, A](func: B => A): PatternsMatcher[A]#Conversion[B] = (a: B) => func(a)
  }

  def create[T: Matchable](values: Iterable[T]): PatternsMatcher[T] =
    new GlobPatternsMatcher[T](values)

  def forLiterals(
      patterns: Iterable[String],
      caseSensitivity: CaseSensitivity = CaseSensitivity.Enabled
  ): PatternsMatcher[String] =
    create(patterns)(
      using Matchable.literal(identity, caseSensitivity)
    )

  def forNamePatterns(
      patterns: Iterable[String],
      caseSensitivity: CaseSensitivity = CaseSensitivity.Enabled
  ): PatternsMatcher[String] =
    create(patterns)(
      using Matchable.namePattern(identity, caseSensitivity)
    )

  // A String matcher with the case sensitivity and the star-in-value mode of `like`
  def createLike(patterns: Iterable[String], like: PatternsMatcher[?]): PatternsMatcher[String] =
    like.starInValue match {
      case StarInValue.Literal  => forLiterals(patterns, like.caseSensitivity)
      case StarInValue.Wildcard => forNamePatterns(patterns, like.caseSensitivity)
    }

  trait Matchable[T] extends Show[T] {
    def caseSensitivity: CaseSensitivity
    def starInValue: StarInValue
  }

  object Matchable {

    def apply[A](
        implicit instance: Matchable[A]
    ): Matchable[A] = instance

    def literal[A](f: A => String, aCaseSensitivity: CaseSensitivity = CaseSensitivity.Enabled): Matchable[A] =
      instance(f, aCaseSensitivity, StarInValue.Literal)

    def namePattern[A](f: A => String, aCaseSensitivity: CaseSensitivity = CaseSensitivity.Enabled): Matchable[A] =
      instance(f, aCaseSensitivity, StarInValue.Wildcard)

    private def instance[A](
        f: A => String,
        aCaseSensitivity: CaseSensitivity,
        aStarInValue: StarInValue
    ): Matchable[A] =
      new Matchable[A] {
        override def show(t: A): String = f(t)

        override def caseSensitivity: CaseSensitivity = aCaseSensitivity

        override def starInValue: StarInValue = aStarInValue
      }

  }

}
