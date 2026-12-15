package local.shadow.boot;

import java.io.IOException;

import local.shadow.CandidateExecution;
import local.shadow.CandidateExecution.Boundary;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;

public final class CandidateHttpInterceptor implements ClientHttpRequestInterceptor {
    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
            throws IOException {
        CandidateExecution.check(Boundary.HTTP);
        return execution.execute(request, body);
    }
}
