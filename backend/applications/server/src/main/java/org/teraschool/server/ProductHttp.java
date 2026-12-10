package org.teraschool.server;

import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;
import org.teraschool.product.api.*;

/** 课程与产品的 HTTP 适配：只做协议转换，授权、校验、版本与审计在应用服务内。 */
@RestController
@RequestMapping(produces = "application/json")
class ProductHttp {
  private final ProductQueries queries;
  private final ProductCommands commands;

  ProductHttp(ProductQueries queries, ProductCommands commands) {
    this.queries = queries;
    this.commands = commands;
  }

  @GetMapping("/api/product/capabilities")
  ProductCapabilities capabilities() {
    return queries.capabilities();
  }

  @GetMapping("/api/product/curriculum-role-scope-options")
  List<ProductQueries.CurriculumScopeOption> curriculumRoleScopeOptions(
      @RequestParam List<UUID> schoolIds) {
    return queries.curriculumScopeOptions(schoolIds);
  }

  @GetMapping("/api/product/catalog")
  ProductCatalog catalog(@RequestParam UUID schoolId) {
    return queries.catalog(schoolId);
  }

  @PostMapping(value = "/api/product/groups", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  ProductGroup createProductGroup(@RequestBody CreateProductGroup command) {
    return commands.createProductGroup(command);
  }

  @PostMapping(value = "/api/product/groups/{id}/update", consumes = "application/json")
  ProductGroup updateProductGroup(@PathVariable UUID id, @RequestBody UpdateProductGroup command) {
    return commands.updateProductGroup(id, command);
  }

  @PostMapping(value = "/api/product/products/{id}/group", consumes = "application/json")
  CourseProduct changeProductGroup(@PathVariable UUID id, @RequestBody ChangeProductGroup command) {
    return commands.changeProductGroup(id, command);
  }

  @PostMapping(value = "/api/product/products/{id}/group/clear", consumes = "application/json")
  CourseProduct clearProductGroup(@PathVariable UUID id, @RequestBody ExpectedVersion command) {
    return commands.clearProductGroup(id, command);
  }

  @GetMapping("/api/product/price-versions")
  List<PriceVersion> priceVersions(@RequestParam UUID productId) {
    return queries.priceVersions(productId);
  }

  /** 指定业务日期可售的价格快照；campusId 非空时按校区可售范围过滤。 */
  @GetMapping("/api/product/sellable")
  List<SellablePrice> sellable(
      @RequestParam UUID schoolId,
      @RequestParam String on,
      @RequestParam(required = false) UUID campusId) {
    return queries.sellable(schoolId, on, campusId);
  }

  /** 产品包含的课程与课时；单课程产品也返回一行。 */
  @GetMapping("/api/product/products/{id}/curricula")
  List<ProductCurriculum> productCurricula(@PathVariable UUID id) {
    return queries.productCurricula(id);
  }

  /** 覆盖产品包含的课程；第一门成为主课程。 */
  @PostMapping(value = "/api/product/products/{id}/curricula", consumes = "application/json")
  CourseProduct setProductCurricula(
      @PathVariable UUID id, @RequestBody SetProductCurricula command) {
    return commands.setProductCurricula(id, command);
  }

  /** 产品的可售校区；空列表表示全校区可售。 */
  @GetMapping("/api/product/products/{id}/campuses")
  List<UUID> productCampuses(@PathVariable UUID id) {
    return queries.productCampuses(id);
  }

  /** 覆盖产品可售校区；空列表表示全校区可售。 */
  @PostMapping(value = "/api/product/products/{id}/campuses", consumes = "application/json")
  CourseProduct setProductCampuses(@PathVariable UUID id, @RequestBody SetProductCampuses command) {
    return commands.setProductCampuses(id, command);
  }

  @PostMapping(value = "/api/product/curricula", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  Curriculum createCurriculum(@RequestBody CreateCurriculum command) {
    return commands.createCurriculum(command);
  }

  @PostMapping(value = "/api/product/curricula/{id}/update", consumes = "application/json")
  Curriculum updateCurriculum(@PathVariable UUID id, @RequestBody UpdateCurriculum command) {
    return commands.updateCurriculum(id, command);
  }

  @PostMapping(value = "/api/product/products", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  CourseProduct createProduct(@RequestBody CreateProduct command) {
    return commands.createProduct(command);
  }

  @PostMapping(value = "/api/product/products/{id}/update", consumes = "application/json")
  CourseProduct updateProduct(@PathVariable UUID id, @RequestBody UpdateProduct command) {
    return commands.updateProduct(id, command);
  }

  @PostMapping(value = "/api/product/price-versions", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  PriceVersion draftPriceVersion(@RequestBody DraftPriceVersion command) {
    return commands.draftPriceVersion(command);
  }

  @PostMapping(value = "/api/product/price-versions/{id}/update", consumes = "application/json")
  PriceVersion updatePriceVersion(@PathVariable UUID id, @RequestBody UpdatePriceVersion command) {
    return commands.updatePriceVersion(id, command);
  }

  /** 发布与停用使用独立权限 PRICE_PUBLISH，不与普通维护合并。 */
  @PostMapping(value = "/api/product/price-versions/{id}/publish", consumes = "application/json")
  PriceVersion publishPriceVersion(@PathVariable UUID id, @RequestBody ExpectedVersion command) {
    return commands.publishPriceVersion(id, command);
  }

  @PostMapping(value = "/api/product/price-versions/{id}/retire", consumes = "application/json")
  PriceVersion retirePriceVersion(@PathVariable UUID id, @RequestBody ExpectedVersion command) {
    return commands.retirePriceVersion(id, command);
  }
}
