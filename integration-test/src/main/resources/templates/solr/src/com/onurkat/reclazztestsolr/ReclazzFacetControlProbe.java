package com.onurkat.reclazztestsolr;

import de.hybris.platform.solrfacetsearch.config.IndexedProperty;
import de.hybris.platform.solrfacetsearch.provider.FacetValueDisplayNameProvider;
import de.hybris.platform.solrfacetsearch.search.SearchQuery;

public class ReclazzFacetControlProbe implements FacetValueDisplayNameProvider {
    @Override public String getDisplayName(SearchQuery query, IndexedProperty property, String raw) {
        return "control/" + raw;
    }
}
