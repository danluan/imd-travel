package br.ufrn.imd.imdtravel.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

import br.ufrn.imd.imdtravel.ImdTravelApplication;
import br.ufrn.imd.imdtravel.controller.dto.BuyTicketResponse;
import br.ufrn.imd.imdtravel.domain.Degradation;
import br.ufrn.imd.imdtravel.service.FakeServices.Fault;

/** P6: os valores guardados sobrevivem a um reinício do IMDTravel com a falha já ligada. */
class CacheRestartTest {

    @TempDir Path dir;

    @Test
    void valoresGuardadosAntesDoReinicioServemDepoisDele() {
        try (FakeServices fake = new FakeServices()) {
            try (ConfigurableApplicationContext app = start(fake)) {
                assertThat(buy(app).degraded()).isFalse();
            }

            fake.flight = Fault.CUT;
            fake.rate("0", "t-errado");

            try (ConfigurableApplicationContext app = start(fake)) {
                BuyTicketResponse resp = buy(app);
                assertThat(resp.degradations())
                        .containsExactly(Degradation.FLIGHT_CACHED, Degradation.RATE_CACHED);
                assertThat(resp.valueUSD()).isEqualByComparingTo("350.50");
                assertThat(resp.rate()).isEqualByComparingTo("5.4784");
                assertThat(resp.rateAsOf()).isEqualTo("t-atual");
            }
        }
    }

    private ConfigurableApplicationContext start(FakeServices fake) {
        return SpringApplication.run(ImdTravelApplication.class,
                "--server.port=0",
                "--imdtravel.sales-dir=" + dir,
                "--imdtravel.airlineshub-url=" + fake.url(),
                "--imdtravel.exchange-url=" + fake.url(),
                "--imdtravel.fidelity-url=" + fake.url());
    }

    private static BuyTicketResponse buy(ConfigurableApplicationContext app) {
        return app.getBean(PurchaseService.class).buy("IMD100", "2026-12-01", "ana", "cid");
    }
}
