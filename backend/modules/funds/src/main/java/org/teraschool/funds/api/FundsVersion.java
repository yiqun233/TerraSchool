package org.teraschool.funds.api;

/** 资金撤销动作。已开正式收据的误录作废须填写原因。 */
public record FundsVersion(Long expectedVersion, String reason) {
  public FundsVersion(Long expectedVersion) {
    this(expectedVersion, null);
  }
}
