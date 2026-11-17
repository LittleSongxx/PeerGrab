package com.peergrab.core.service.query;

import com.peergrab.core.model.errand.ErrandType;
import com.peergrab.core.model.pricing.CampusBuilding;
import com.peergrab.core.model.pricing.Quote;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.core.repository.pricing.CampusBuildingRepository;
import com.peergrab.core.service.pricing.ErrandPricingService;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

class ErrandViewServiceTest {
    private ErrandViewService views(double rate) {
        return new ErrandViewService(mock(ErrandRepository.class), mock(CampusBuildingRepository.class),
                mock(ErrandActionResolver.class), rate);
    }

    @ParameterizedTest
    @CsvSource({"0.05,350,17", "0.29,350,101", "0.29,100,29", "0,350,0", "0.99,350,346"})
    void quoteAndPublishViewsUseConfiguredRateAndSettlementRounding(double rate, long fee, long expected) {
        var pickup = new CampusBuilding(1, 1, "pickup", 45, 126, 6, true);
        var delivery = new CampusBuilding(2, 1, "delivery", 45.001, 126, 6, true);
        var quote = new Quote(1, ErrandType.DELIVERY, 3, 1, 2, 1, 2,
                178, 1, fee, 0, 0, fee, false, false);
        var card = views(rate).quotedView(new ErrandPricingService.Quoted(quote, pickup, delivery));
        assertEquals(String.valueOf(expected), card.get("commissionCents"));
        assertEquals(String.valueOf(fee), card.get("totalCents"));
    }

    @ParameterizedTest
    @CsvSource({"0.05,350,17", "0.29,350,101", "0.29,100,29", "0,350,0", "0.99,350,346"})
    void detailViewsUseTheSameCommissionForCachedStringAmounts(double rate, long fee, long expected) {
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("quotedFeeCents", String.valueOf(fee));
        views(rate).decorateLocation(card);
        Map<?, ?> quote = (Map<?, ?>) card.get("quote");
        assertEquals(expected, quote.get("commissionCents"));
        assertEquals(fee, quote.get("totalCents"));
    }

    @ParameterizedTest
    @CsvSource({"-0.01", "1", "NaN", "Infinity"})
    void invalidCommissionRatesFailAtConstruction(double rate) {
        assertThrows(IllegalArgumentException.class, () -> views(rate));
    }
}
