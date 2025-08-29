package com.google.fcp.aggregation;
public interface AggregationSessionFactory {
    public AggregationSession createFromByteArray(byte[] plan);
}
