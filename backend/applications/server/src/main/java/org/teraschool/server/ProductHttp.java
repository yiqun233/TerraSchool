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
  private final ClassModelQueries classModelQueries;
  private final ClassModelCommands classModelCommands;
  private final CampusPriceQueries campusPriceQueries;
  private final CampusPriceCommands campusPriceCommands;
  private final GoodsQueries goodsQueries;
  private final GoodsCommands goodsCommands;

  ProductHttp(
      ProductQueries queries,
      ProductCommands commands,
      ClassModelQueries classModelQueries,
      ClassModelCommands classModelCommands,
      CampusPriceQueries campusPriceQueries,
      CampusPriceCommands campusPriceCommands,
      GoodsQueries goodsQueries,
      GoodsCommands goodsCommands) {
    this.queries = queries;
    this.commands = commands;
    this.classModelQueries = classModelQueries;
    this.classModelCommands = classModelCommands;
    this.campusPriceQueries = campusPriceQueries;
    this.campusPriceCommands = campusPriceCommands;
    this.goodsQueries = goodsQueries;
    this.goodsCommands = goodsCommands;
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

  // ------------------------------------------------------------ 班型目录

  /** 班型目录：名称、默认容量、结算模式映射与状态；被班级引用后不可删。 */
  @GetMapping("/api/product/class-models")
  List<ClassModel> classModels(@RequestParam UUID schoolId) {
    return classModelQueries.classModels(schoolId);
  }

  @PostMapping(value = "/api/product/class-models", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  ClassModel createClassModel(@RequestBody CreateClassModel command) {
    return classModelCommands.createClassModel(command);
  }

  @PostMapping(value = "/api/product/class-models/{id}/update", consumes = "application/json")
  ClassModel updateClassModel(@PathVariable UUID id, @RequestBody UpdateClassModel command) {
    return classModelCommands.updateClassModel(id, command);
  }

  /** 旧值导入：按编码补齐学校缺失的班型，已存在的不覆盖。 */
  @PostMapping(value = "/api/product/class-models/import", consumes = "application/json")
  List<ClassModel> importClassModels(@RequestBody ImportClassModels command) {
    return classModelCommands.importClassModels(command);
  }

  @PostMapping(value = "/api/product/class-models/{id}/delete", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
  void deleteClassModel(@PathVariable UUID id, @RequestBody ExpectedVersion command) {
    classModelCommands.deleteClassModel(id, command);
  }

  // -------------------------------------------------------- 价格版本校区差异价

  /** 同一价格版本按校区覆盖课程/课时/金额；草稿可改，发布时冻结为快照。 */
  @GetMapping("/api/product/price-versions/{id}/campus-prices")
  List<CampusPrice> campusPrices(@PathVariable UUID id) {
    return campusPriceQueries.campusPrices(id);
  }

  @PostMapping(
      value = "/api/product/price-versions/{id}/campus-prices",
      consumes = "application/json")
  List<CampusPrice> saveCampusPrices(@PathVariable UUID id, @RequestBody SaveCampusPrices command) {
    campusPriceCommands.saveCampusPrices(id, command);
    return campusPriceQueries.campusPrices(id);
  }

  /** 本校校区列表：差异价按校区维护，需要先列出可选的校区。 */
  @GetMapping("/api/product/schools/{schoolId}/campuses")
  List<CampusPriceQueries.CampusOption> campusOptions(@PathVariable UUID schoolId) {
    return campusPriceQueries.campuses(schoolId);
  }

  // ------------------------------------------------------------ 商品目录

  @GetMapping("/api/product/goods")
  List<Goods> goods(@RequestParam UUID schoolId) {
    return goodsQueries.goods(schoolId);
  }

  @PostMapping(value = "/api/product/goods", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  Goods createGoods(@RequestBody CreateGoods command) {
    return goodsCommands.createGoods(command);
  }

  @PostMapping(value = "/api/product/goods/{id}/update", consumes = "application/json")
  Goods updateGoods(@PathVariable UUID id, @RequestBody UpdateGoods command) {
    return goodsCommands.updateGoods(id, command);
  }
}
