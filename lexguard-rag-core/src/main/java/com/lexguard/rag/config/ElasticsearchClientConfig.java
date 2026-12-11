package com.lexguard.rag.config;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.URI;

@Configuration
public class ElasticsearchClientConfig {

    @Value("${lexguard.es.uri:http://127.0.0.1:9200}")
    private String esUri;

    @Bean(destroyMethod = "close")
    public RestClient lexGuardEsRestClient() {
        URI uri = URI.create(esUri);
        int port = uri.getPort() > 0 ? uri.getPort() : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 9200);
        return RestClient.builder(new HttpHost(uri.getHost(), port, uri.getScheme())).build();
    }

    @Bean
    public ElasticsearchClient elasticsearchClient(RestClient lexGuardEsRestClient) {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        RestClientTransport transport = new RestClientTransport(
                lexGuardEsRestClient,
                new JacksonJsonpMapper(mapper)
        );
        return new ElasticsearchClient(transport);
    }
}
