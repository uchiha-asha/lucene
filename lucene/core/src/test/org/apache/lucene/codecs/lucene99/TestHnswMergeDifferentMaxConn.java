/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.lucene.codecs.lucene99;

import static org.apache.lucene.search.DocIdSetIterator.NO_MORE_DOCS;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.apache.lucene.codecs.hnsw.HnswGraphProvider;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.KnnFloatVectorField;
import org.apache.lucene.index.CodecReader;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.LogDocMergePolicy;
import org.apache.lucene.search.KnnFloatVectorQuery;
import org.apache.lucene.store.Directory;
import org.apache.lucene.tests.util.LuceneTestCase;
import org.apache.lucene.tests.util.TestUtil;
import org.apache.lucene.util.NamedThreadFactory;
import org.apache.lucene.util.hnsw.HnswGraph;

/**
 * Merges segments whose HNSW graphs were built with a different maxConn (M), as happens when an
 * application changes the format's M on an existing index. The merge reuses the largest graph as
 * its base, so the merged graph keeps that graph's maxConn, whatever M the writer is configured
 * with.
 */
public class TestHnswMergeDifferentMaxConn extends LuceneTestCase {

  private static final String FIELD = "v";
  private static final int DIM = 16;
  private static final int BEAM_WIDTH = 32;
  private static final int SMALL_M = 4;
  private static final int LARGE_M = 16;
  // the first segment is the larger one, so its graph is the base of the merge
  private static final int NUM_BASE_DOCS = 500;
  private static final int NUM_OTHER_DOCS = 100;

  public void testLowerMaxConn() throws Exception {
    doTestMerge(LARGE_M, SMALL_M, null);
  }

  public void testHigherMaxConn() throws Exception {
    doTestMerge(SMALL_M, LARGE_M, null);
  }

  public void testLowerMaxConnConcurrentMerge() throws Exception {
    doTestConcurrentMerge(LARGE_M, SMALL_M);
  }

  public void testHigherMaxConnConcurrentMerge() throws Exception {
    doTestConcurrentMerge(SMALL_M, LARGE_M);
  }

  private void doTestConcurrentMerge(int baseM, int newM) throws Exception {
    ExecutorService exec =
        Executors.newFixedThreadPool(2, new NamedThreadFactory("hnsw-merge-worker"));
    try {
      doTestMerge(baseM, newM, exec);
    } finally {
      exec.shutdown();
      assertTrue(exec.awaitTermination(30, TimeUnit.SECONDS));
    }
  }

  private void doTestMerge(int baseM, int newM, ExecutorService exec) throws Exception {
    try (Directory dir = newDirectory()) {
      try (IndexWriter w = new IndexWriter(dir, config(baseM, exec))) {
        addDocs(w, NUM_BASE_DOCS);
      }
      try (IndexWriter w = new IndexWriter(dir, config(newM, exec))) {
        addDocs(w, NUM_OTHER_DOCS);
        w.commit();
        try (DirectoryReader reader = DirectoryReader.open(w)) {
          assertEquals(2, reader.leaves().size());
        }
        w.forceMerge(1);
      }

      try (DirectoryReader reader = DirectoryReader.open(dir)) {
        assertEquals(1, reader.leaves().size());
        CodecReader leaf = (CodecReader) reader.leaves().get(0).reader();
        HnswGraph graph = ((HnswGraphProvider) leaf.getVectorReader()).getGraph(FIELD);
        assertEquals(NUM_BASE_DOCS + NUM_OTHER_DOCS, graph.size());
        assertEquals(
            "the merged graph must keep the maxConn of the base graph", baseM, graph.maxConn());
        assertNeighborCountsWithinMaxConn(graph);

        KnnFloatVectorQuery query = new KnnFloatVectorQuery(FIELD, randomVector(), 10);
        assertEquals(10, newSearcher(reader).search(query, 10).scoreDocs.length);
      }
    }
  }

  private static void assertNeighborCountsWithinMaxConn(HnswGraph graph) throws IOException {
    for (int level = 0; level < graph.numLevels(); level++) {
      int limit = level == 0 ? 2 * graph.maxConn() : graph.maxConn();
      HnswGraph.NodesIterator nodes = graph.getNodesOnLevel(level);
      while (nodes.hasNext()) {
        int node = nodes.nextInt();
        graph.seek(level, node);
        int count = 0;
        while (graph.nextNeighbor() != NO_MORE_DOCS) {
          count++;
        }
        assertTrue(
            "node " + node + " on level " + level + " has " + count + " > " + limit + " neighbors",
            count <= limit);
      }
    }
  }

  private static IndexWriterConfig config(int m, ExecutorService exec) {
    // tinySegmentsThreshold=0 so that both segments get a graph, however small they are
    Lucene99HnswVectorsFormat format =
        exec == null
            ? new Lucene99HnswVectorsFormat(m, BEAM_WIDTH, 0)
            : new Lucene99HnswVectorsFormat(m, BEAM_WIDTH, 2, exec, 0);
    // newIndexWriterConfig() would randomize the codec and the merge policy. Each writer flushes
    // one segment, and LogDocMergePolicy does not merge two segments on its own.
    return new IndexWriterConfig()
        .setCodec(TestUtil.alwaysKnnVectorsFormat(format))
        .setMergePolicy(new LogDocMergePolicy());
  }

  private static void addDocs(IndexWriter w, int numDocs) throws IOException {
    for (int i = 0; i < numDocs; i++) {
      Document doc = new Document();
      doc.add(new KnnFloatVectorField(FIELD, randomVector()));
      w.addDocument(doc);
    }
  }

  private static float[] randomVector() {
    float[] v = new float[DIM];
    for (int i = 0; i < DIM; i++) {
      v[i] = random().nextFloat();
    }
    return v;
  }
}
