package protocatalyst.bench.tpch

import org.apache.spark.sql.Encoder
import org.apache.spark.sql.catalyst.encoders.ExpressionEncoder

import protocatalyst.encoder.spark.AgnosticDerivation.{deriveAgnosticEncoder as mirror, given}
import protocatalyst.encoder.spark.QuotedAgnosticDerivation.deriveAgnosticEncoder as quoted
import protocatalyst.encoder.spark.tpch.Schemas

/** The eight TPC-H encoders of the real-query benchmark, from one drop-in form. Each form is its
  * own object, so a driver JVM loads only the form it measures; `QueryColdStartProto` picks one
  * before any timer starts, and every encoder is derived at its own call site here, as before.
  */
sealed trait TpchDropInEncoders:
  /** The `side` column in `raw.csv`. The `Mirror` form keeps `proto`, its name in earlier runs. */
  def side: String
  def lineitem: Encoder[Schemas.Lineitem]
  def orders: Encoder[Schemas.Orders]
  def customer: Encoder[Schemas.Customer]
  def part: Encoder[Schemas.Part]
  def supplier: Encoder[Schemas.Supplier]
  def partSupp: Encoder[Schemas.PartSupp]
  def nation: Encoder[Schemas.Nation]
  def region: Encoder[Schemas.Region]

object TpchDropInEncoders:
  def forForm(form: String): TpchDropInEncoders = form match
    case "mirror" => MirrorTpchEncoders
    case "quoted" => QuotedTpchEncoders
    case other    => sys.error(s"unknown drop-in form: $other (expected mirror|quoted)")

object MirrorTpchEncoders extends TpchDropInEncoders:
  val side = "proto"
  def lineitem = ExpressionEncoder(mirror[Schemas.Lineitem])
  def orders = ExpressionEncoder(mirror[Schemas.Orders])
  def customer = ExpressionEncoder(mirror[Schemas.Customer])
  def part = ExpressionEncoder(mirror[Schemas.Part])
  def supplier = ExpressionEncoder(mirror[Schemas.Supplier])
  def partSupp = ExpressionEncoder(mirror[Schemas.PartSupp])
  def nation = ExpressionEncoder(mirror[Schemas.Nation])
  def region = ExpressionEncoder(mirror[Schemas.Region])

object QuotedTpchEncoders extends TpchDropInEncoders:
  val side = "quoted"
  def lineitem = ExpressionEncoder(quoted[Schemas.Lineitem])
  def orders = ExpressionEncoder(quoted[Schemas.Orders])
  def customer = ExpressionEncoder(quoted[Schemas.Customer])
  def part = ExpressionEncoder(quoted[Schemas.Part])
  def supplier = ExpressionEncoder(quoted[Schemas.Supplier])
  def partSupp = ExpressionEncoder(quoted[Schemas.PartSupp])
  def nation = ExpressionEncoder(quoted[Schemas.Nation])
  def region = ExpressionEncoder(quoted[Schemas.Region])
