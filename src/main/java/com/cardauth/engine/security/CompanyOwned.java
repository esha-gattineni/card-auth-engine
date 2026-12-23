package com.cardauth.engine.security;

import java.util.UUID;

/** A live event about one company. Events without an owner only go to the bank's own staff. */
public interface CompanyOwned {

    UUID companyId();
}
