package io.github.mhnuk2007.finsim.samples.atm;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Sends the ID of the dispense records with every reply, errors included. */
@Component
class StoreIdFilter extends OncePerRequestFilter {

  private final AtmService atm;

  StoreIdFilter(AtmService atm) {
    this.atm = atm;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    response.setHeader("FinSim-Store-Id", atm.storeId());
    chain.doFilter(request, response);
  }
}
