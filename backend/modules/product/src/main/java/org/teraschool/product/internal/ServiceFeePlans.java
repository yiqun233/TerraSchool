package org.teraschool.product.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import org.jooq.JSONB;
import org.teraschool.product.api.PriceServiceFee;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

final class ServiceFeePlans {
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private ServiceFeePlans() {}

  static List<PriceServiceFee> read(JSONB stored) {
    return stored == null
        ? List.of()
        : JSON.readValue(stored.data(), new TypeReference<List<PriceServiceFee>>() {});
  }

  static JSONB validate(List<PriceServiceFee> input, BigDecimal total) {
    if (input == null || input.isEmpty()) return null;
    if (input.size() > 30) throw new IllegalArgumentException("服务费项目最多 30 项");
    var names = new HashSet<String>();
    var normalized = new ArrayList<PriceServiceFee>();
    var sum = BigDecimal.ZERO;
    for (var fee : input) {
      var name = fee == null || fee.name() == null ? "" : fee.name().strip();
      if (name.isEmpty()
          || name.length() > 80
          || name.codePoints().anyMatch(Character::isISOControl)
          || !names.add(name)) throw new IllegalArgumentException("服务费项目名称不能为空、重复或超长");
      if (fee.amount() == null || !fee.amount().matches("[0-9]{1,12}(\\.[0-9]{1,2})?"))
        throw new IllegalArgumentException("服务费项目金额须为最多两位小数");
      var amount = new BigDecimal(fee.amount()).setScale(2, RoundingMode.UNNECESSARY);
      if (amount.signum() <= 0) throw new IllegalArgumentException("服务费项目金额须大于零");
      var policy = fee.refundPolicy() == null ? "STANDARD" : fee.refundPolicy();
      if (!java.util.Set.of("STANDARD", "GOODS", "THIRD_PARTY", "NON_REFUNDABLE", "EXTERNAL")
          .contains(policy)) throw new IllegalArgumentException("无效服务费退费政策");
      normalized.add(new PriceServiceFee(name, amount.toPlainString(), policy));
      sum = sum.add(amount);
    }
    if (sum.compareTo(total) != 0) throw new IllegalArgumentException("项目金额合计须等于服务费总额");
    return JSONB.valueOf(JSON.writeValueAsString(normalized));
  }
}
