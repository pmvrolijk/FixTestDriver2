package nl.lamia.fixtestdriver;

import nl.lamia.fixtestdriver.service.MessageTransformationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import quickfix.Group;
import quickfix.Message;

import java.net.URL;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Verifies that repeating groups (and nested sub-groups) in send lines survive transformation. */
class MessageTransformationServiceGroupTest {

    private MessageTransformationService service;

    @BeforeEach
    void setUp() throws Exception {
        URL resourceDir = getClass().getClassLoader().getResource("config/quickfix-fix44");
        assertThat(resourceDir).isNotNull();
        service = new MessageTransformationService(null, null);
        ReflectionTestUtils.setField(service, "dictionaryPath", resourceDir.getPath());
        service.init();
    }

    private static String body(Message m) {
        String s = m.toString().replace('\001', '|');
        // strip header up to and including 35=..., and the trailer
        int start = s.indexOf("|35=");
        return s.substring(s.indexOf('|', start + 1) + 1, s.lastIndexOf("10="));
    }

    @Test
    void buildsPartiesGroupInScriptOrder() throws Exception {
        Message msg = service.transform(
                "8=FIX.4.4|9=0|35=D|49=CLT|56=SRV|11=ORD1|21=1|55=AAPL|54=1|60=20260101-10:00:00|38=100|40=1|"
                        + "453=2|448=TRADER1|447=D|452=11|448=FIRM1|447=D|452=1|10=000");

        List<Group> parties = msg.getGroups(453);
        assertThat(parties).hasSize(2);
        assertThat(parties.get(0).getString(448)).isEqualTo("TRADER1");
        assertThat(parties.get(0).getString(452)).isEqualTo("11");
        assertThat(parties.get(1).getString(448)).isEqualTo("FIRM1");
        assertThat(parties.get(1).getString(452)).isEqualTo("1");

        assertThat(body(msg)).contains("453=2|448=TRADER1|447=D|452=11|448=FIRM1|447=D|452=1|");
        assertThat(msg.getHeader().getString(49)).isEqualTo("CLT");
    }

    @Test
    void buildsNestedPartySubGroups() throws Exception {
        Message msg = service.transform(
                "8=FIX.4.4|35=D|49=CLT|56=SRV|11=ORD1|21=1|55=AAPL|54=1|60=20260101-10:00:00|38=100|40=1|"
                        + "453=1|448=TRADER1|447=D|452=11|802=2|523=DESK-A|803=4|523=LDN|803=25|");

        Group party = msg.getGroups(453).get(0);
        List<Group> subs = party.getGroups(802);
        assertThat(subs).hasSize(2);
        assertThat(subs.get(0).getString(523)).isEqualTo("DESK-A");
        assertThat(subs.get(1).getString(523)).isEqualTo("LDN");
        assertThat(body(msg)).contains("453=1|448=TRADER1|447=D|452=11|802=2|523=DESK-A|803=4|523=LDN|803=25|");
    }

    @Test
    void bodyFieldAfterGroupReturnsToMessageLevel() throws Exception {
        Message msg = service.transform(
                "8=FIX.4.4|35=D|49=CLT|56=SRV|11=ORD1|453=1|448=TRADER1|447=D|452=11|55=AAPL|54=1|38=100|40=1|");

        assertThat(msg.getGroups(453)).hasSize(1);
        assertThat(msg.getString(55)).isEqualTo("AAPL");
        assertThat(msg.getGroups(453).get(0).isSetField(55)).isFalse();
    }

    @Test
    void keepsDeclaredGroupCountForNegativeTests() throws Exception {
        Message msg = service.transform(
                "8=FIX.4.4|35=D|49=CLT|56=SRV|11=ORD1|453=3|448=TRADER1|447=D|452=11|55=AAPL|");

        assertThat(msg.getString(453)).isEqualTo("3");
        assertThat(msg.getGroups(453)).hasSize(1);
    }

    // ─── Expect side ───────────────────────────────────────────────────────────

    private static final String HDR = "8=FIX.4.4|9=100|35=D|34=7|49=SRV|56=CLT|52=20260101-10:00:00|";

    /** Received message as the engine would deliver it, with groups intact. */
    private Message received(String body) throws Exception {
        return new Message((HDR + body + "10=000|").replace('|', '\001'),
                dictionary(), false);
    }

    private quickfix.DataDictionary dictionary() throws Exception {
        return new quickfix.DataDictionary(getClass().getClassLoader()
                .getResource("config/quickfix-fix44/FIX44.xml").getPath());
    }

    private MessageTransformationService.MessageDiff diff(Message received, String expectedBody) {
        return service.diff(received, "8=FIX.4.4|35=D|49=SRV|56=CLT|" + expectedBody,
                MessageTransformationService.DYNAMIC_TAGS, true);
    }

    @Test
    void expectMatchesEveryPartyEntry() throws Exception {
        Message rcv = received("11=ORD1|453=2|448=TRADER1|447=D|452=11|448=FIRM1|447=D|452=1|55=AAPL|");

        assertThat(diff(rcv, "11=ORD1|453=2|448=TRADER1|447=D|452=11|448=FIRM1|447=D|452=1|55=AAPL|").matches()).isTrue();
    }

    @Test
    void expectDetectsMismatchInFirstPartyEntry() throws Exception {
        // Previously only the last 448 survived, so a wrong first party went unnoticed.
        Message rcv = received("11=ORD1|453=2|448=TRADER1|447=D|452=11|448=FIRM1|447=D|452=1|55=AAPL|");

        MessageTransformationService.MessageDiff result =
                diff(rcv, "11=ORD1|453=2|448=WRONG|447=D|452=11|448=FIRM1|447=D|452=1|55=AAPL|");

        assertThat(result.matches()).isFalse();
        assertThat(result.fields())
                .filteredOn(f -> f.status() == MessageTransformationService.DiffStatus.MISMATCH)
                .extracting(MessageTransformationService.FieldDiff::path)
                .containsExactly("453[1].448");
        assertThat(result.formatted()).contains("«448=WRONG»").contains("«448=TRADER1»");
    }

    @Test
    void expectDetectsMissingPartyEntry() throws Exception {
        Message rcv = received("11=ORD1|453=1|448=TRADER1|447=D|452=11|55=AAPL|");

        MessageTransformationService.MessageDiff result =
                diff(rcv, "11=ORD1|453=<\\d+>|448=TRADER1|447=D|452=11|448=FIRM1|447=D|452=1|55=AAPL|");

        assertThat(result.matches()).isFalse();
        assertThat(result.fields())
                .filteredOn(f -> f.status() == MessageTransformationService.DiffStatus.MISSING)
                .extracting(MessageTransformationService.FieldDiff::path)
                .containsExactly("453[2].448", "453[2].447", "453[2].452");
    }

    @Test
    void expectComparesNestedSubGroups() throws Exception {
        Message rcv = received("11=ORD1|453=1|448=TRADER1|447=D|452=11|802=2|523=DESK-A|803=4|523=LDN|803=25|55=AAPL|");

        assertThat(diff(rcv, "453=1|448=TRADER1|802=2|523=DESK-A|803=4|523=LDN|803=25|").matches()).isTrue();
        MessageTransformationService.MessageDiff bad = diff(rcv, "453=1|448=TRADER1|802=2|523=DESK-A|523=PAR|");
        assertThat(bad.matches()).isFalse();
        assertThat(bad.fields())
                .filteredOn(f -> f.status() == MessageTransformationService.DiffStatus.MISMATCH)
                .extracting(MessageTransformationService.FieldDiff::path)
                .containsExactly("453[1].802[2].523");
    }

    @Test
    void capturesVariableFromSpecificGroupEntry() throws Exception {
        Message rcv = received("11=ORD1|453=2|448=TRADER1|447=D|452=11|448=FIRM1|447=D|452=1|55=AAPL|");

        Map<String, String> vars = service.captureVariables(rcv,
                "8=FIX.4.4|35=D|453=2|448=<.*>->TRADER|448=<.*>->FIRM|");

        assertThat(vars).containsEntry("TRADER", "TRADER1").containsEntry("FIRM", "FIRM1");
    }
}
