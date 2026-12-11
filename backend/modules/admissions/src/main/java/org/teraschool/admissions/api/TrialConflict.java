package org.teraschool.admissions.api;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

/** 试听业务冲突：容量已满、重复预约、状态非法、版本冲突等，统一映射为 409。 */
@ResponseStatus(HttpStatus.CONFLICT)
public class TrialConflict extends RuntimeException {
  public TrialConflict(String code) {
    super(code);
  }

  public String code() {
    return getMessage();
  }
}
