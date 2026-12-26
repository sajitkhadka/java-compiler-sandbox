package me.sajit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class SiteAddressTest {

    @Autowired
    private MockMvc mvc;

    @Test
    void pagesOnOtherAddressesRedirect() throws Exception {
        for (String host : new String[]{"www.jvmpad.com", "java-sandbox.sajitkhadka.com"}) {
            mvc.perform(get("http://" + host + "/docs?a=1"))
                    .andExpect(status().isFound())
                    .andExpect(header().string("Location", "https://jvmpad.com/docs?a=1"));
        }
    }

    @Test
    void mainAddressAndHealthProbesAreServed() throws Exception {
        for (String host : new String[]{"jvmpad.com", "10.42.0.7:8080", "localhost"}) {
            mvc.perform(get("http://" + host + "/")).andExpect(status().isOk());
        }
    }

    @Test
    void oldApiAddressStillAnswers() throws Exception {
        mvc.perform(post("http://java-sandbox.sajitkhadka.com/api/check")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"class Main {}\"}"))
                .andExpect(status().isOk());
    }

    @Test
    void redirectCannotLeaveTheSite() throws Exception {
        mvc.perform(get(java.net.URI.create("http://www.jvmpad.com//evil.example/")))
                .andExpect(header().string("Location", org.hamcrest.Matchers.startsWith("https://jvmpad.com/")));
    }
}
