package org.teraschool.server;

import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.teraschool.enrollment.api.*;

/**
 * 优惠活动与优惠券的 HTTP 适配。
 *
 * <p>授权、数量上限、叠加顺序、幂等与审计都在 {@code PromotionService} 内；这里只做路径与请求体绑定。
 */
@RestController
@RequestMapping(produces = "application/json")
class PromotionHttp {
  private final PromotionQueries queries;
  private final PromotionCommands commands;

  PromotionHttp(PromotionQueries queries, PromotionCommands commands) {
    this.queries = queries;
    this.commands = commands;
  }

  @GetMapping("/api/enrollment/promotions")
  ResponseEntity<PromotionQueries.PromotionPage> list(
      @RequestParam UUID schoolId, @RequestParam(required = false) String status) {
    return noStore(new PromotionQueries.PromotionPage(queries.list(schoolId, status)));
  }

  /** 优惠活动页面可读的学校范围；没有可读学校时返回空列表，不退化成“看全部”。 */
  @GetMapping("/api/enrollment/promotions/capabilities")
  ResponseEntity<PromotionQueries.PromotionCapabilities> capabilities() {
    return noStore(queries.capabilities());
  }

  @PostMapping(value = "/api/enrollment/promotions", consumes = "application/json")
  ResponseEntity<PromotionQueries.PromotionView> create(
      @RequestBody PromotionCommands.PromotionCreate command) {
    return ResponseEntity.status(HttpStatus.CREATED)
        .cacheControl(CacheControl.noStore())
        .body(commands.create(command));
  }

  @PutMapping(value = "/api/enrollment/promotions/{id}", consumes = "application/json")
  ResponseEntity<PromotionQueries.PromotionView> update(
      @PathVariable UUID id, @RequestBody PromotionCommands.PromotionUpdate command) {
    return noStore(commands.update(id, command));
  }

  @PostMapping(value = "/api/enrollment/promotions/{id}/coupons", consumes = "application/json")
  ResponseEntity<PromotionCommands.IssuedCodes> issueCoupons(
      @PathVariable UUID id, @RequestBody PromotionCommands.CouponIssue command) {
    return ResponseEntity.status(HttpStatus.CREATED)
        .cacheControl(CacheControl.noStore())
        .body(commands.issueCoupons(id, command));
  }

  @GetMapping("/api/enrollment/promotions/{id}/coupons")
  ResponseEntity<PromotionQueries.CouponPage> coupons(
      @PathVariable UUID id, @RequestParam(required = false) String status) {
    return noStore(new PromotionQueries.CouponPage(queries.coupons(id, status)));
  }

  /** 按券码查券：报名页先确认规则，再用同一个码核销。 */
  @GetMapping("/api/enrollment/coupons")
  ResponseEntity<PromotionQueries.CouponLookup> coupon(@RequestParam String code) {
    return noStore(queries.coupon(code));
  }

  /** 核销试算：算优惠金额、是否需审批、以及可复用的已通过审批单；不写任何事实。 */
  @GetMapping("/api/enrollment/enrollments/{id}/promotions/quote")
  ResponseEntity<PromotionQuote> quote(
      @PathVariable UUID id,
      @RequestParam(required = false) UUID promotionId,
      @RequestParam(required = false) String couponCode) {
    return noStore(queries.quote(id, new QuotePromotion(promotionId, couponCode)));
  }

  /** 选用活动或券核销到报名：写 discount 事实、负向应收与审计，超应收直接 409。 */
  @PostMapping(value = "/api/enrollment/enrollments/{id}/promotions", consumes = "application/json")
  ResponseEntity<PromotionCommands.RedeemResult> redeem(
      @PathVariable UUID id, @RequestBody PromotionCommands.ApplyPromotion command) {
    return noStore(commands.redeem(id, command));
  }

  @GetMapping("/api/enrollment/enrollments/{id}/promotions")
  ResponseEntity<PromotionQueries.RedemptionPage> redemptions(@PathVariable UUID id) {
    return noStore(new PromotionQueries.RedemptionPage(queries.redemptions(id)));
  }

  private static <T> ResponseEntity<T> noStore(T body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }
}
