package com.example;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;

import io.github.cdimascio.dotenv.Dotenv;

import org.bson.Document;
import org.bson.conversions.Bson;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import org.json.JSONObject;
import org.json.JSONArray;
import io.github.cdimascio.dotenv.Dotenv;

import java.util.ArrayList;
import java.util.List;

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.*;

public class Main {
    
    private static MongoDatabase database;
    private static BedrockRuntimeClient bedrockClient;
    
    // Fetch movies with non-empty fullplot field
    public static List<Document> fetchMovies(int limit) {
        MongoCollection<Document> collection = database.getCollection("movies");
        
        // Filter: fullplot exists, not null, not empty string
        Bson filter = and(
            exists("fullplot", true),
            ne("fullplot", null),
            ne("fullplot", "")
        );
        
        List<Document> movies = new ArrayList<>();
        collection.find(filter).limit(limit).into(movies);
        
        System.out.println("Fetched " + movies.size() + " movies with fullplot field");
        return movies;
    }
    
    // Generate embedding vector using Ollama (local)
    public static List<Double> generateEmbedding(String text) throws Exception {
        // Ollama API endpoint (runs locally on port 11434)
        String ollamaUrl = "http://localhost:11434/api/embeddings";
        
        // Create request payload for Ollama
        JSONObject payload = new JSONObject();
        payload.put("model", "nomic-embed-text");
        payload.put("prompt", text);
        
        // Send HTTP POST request to Ollama
        java.net.HttpURLConnection conn = (java.net.HttpURLConnection) 
            new java.net.URL(ollamaUrl).openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setDoOutput(true);
        
        // Write request body
        try (java.io.OutputStream os = conn.getOutputStream()) {
            os.write(payload.toString().getBytes("utf-8"));
        }
        
        // Read response
        StringBuilder response = new StringBuilder();
        try (java.io.BufferedReader br = new java.io.BufferedReader(
                new java.io.InputStreamReader(conn.getInputStream(), "utf-8"))) {
            String line;
            while ((line = br.readLine()) != null) {
                response.append(line);
            }
        }
        
        // Parse response to extract embedding vector
        JSONObject jsonResponse = new JSONObject(response.toString());
        JSONArray embeddingArray = jsonResponse.getJSONArray("embedding");
        
        // Convert JSONArray to List<Double>
        List<Double> embedding = new ArrayList<>();
        for (int i = 0; i < embeddingArray.length(); i++) {
            embedding.add(embeddingArray.getDouble(i));
        }
        
        return embedding;
    }
    
    /* BEDROCK CODE - COMMENTED OUT UNTIL QUOTA APPROVED
    // Generate embedding vector using AWS Bedrock Titan model
    public static List<Double> generateEmbeddingBedrock(String text) throws Exception {
        String modelId = "amazon.titan-embed-text-v1";
        
        // Create request payload
        JSONObject payload = new JSONObject();
        payload.put("inputText", text);
        
        // Invoke Bedrock model
        InvokeModelRequest request = InvokeModelRequest.builder()
                .modelId(modelId)
                .body(SdkBytes.fromUtf8String(payload.toString()))
                .build();
        
        InvokeModelResponse response = bedrockClient.invokeModel(request);
        
        // Parse response to extract embedding vector
        String responseBody = response.body().asUtf8String();
        JSONObject jsonResponse = new JSONObject(responseBody);
        JSONArray embeddingArray = jsonResponse.getJSONArray("embedding");
        
        // Convert JSONArray to List<Double>
        List<Double> embedding = new ArrayList<>();
        for (int i = 0; i < embeddingArray.length(); i++) {
            embedding.add(embeddingArray.getDouble(i));
        }
        
        return embedding;
    }
    */
    
    // Update movie document with embedding vector
    public static boolean updateMovieWithEmbedding(Object movieId, List<Double> embedding) {
        MongoCollection<Document> collection = database.getCollection("movies");
        
        try {
            // Filter by _id field
            Bson filter = eq("_id", movieId);
            
            // Update operation: add fullplot_embedding field
            Bson update = set("fullplot_embedding", embedding);
            
            // Execute update
            com.mongodb.client.result.UpdateResult result = collection.updateOne(filter, update);
            
            // Success if document was matched (even if not modified - means embedding already exists)
            return result.getMatchedCount() > 0;
        } catch (Exception e) {
            System.err.println("Failed to update movie " + movieId + ": " + e.getMessage());
            return false;
        }
    }
    
    // Search for similar movies based on user query using vector search
    public static List<Document> searchSimilarMovies(String userQuery, int limit) throws Exception {
        System.out.println("\n=== Searching for similar movies ===");
        System.out.println("Query: " + userQuery);
        
        // Step 1: Generate embedding for user query
        List<Double> queryEmbedding = generateEmbedding(userQuery);
        System.out.println("Generated query embedding (" + queryEmbedding.size() + " dimensions)");
        
        // Step 2: Build MongoDB vector search aggregation pipeline
        MongoCollection<Document> collection = database.getCollection("movies");
        
        // Create $vectorSearch stage
        // This is like search instructions like what to search for and where to search
        Document vectorSearchStage = new Document("$vectorSearch", 
            new Document("index", "movie_vector_index")
                .append("path", "fullplot_embedding")
                .append("queryVector", queryEmbedding)
                .append("numCandidates", 100)  // Number of candidates to consider
                .append("limit", limit)         // Top N results to return
        );
        
        // Create $project stage to include relevant fields and similarity score
        Document projectStage = new Document("$project", 
            new Document("title", 1)
                .append("year", 1)
                .append("plot", 1)
                .append("genres", 1)
                .append("awards", 1)           // Includes wins, nominations, text
                .append("imdb", 1)             // Includes rating, votes
                .append("score", new Document("$meta", "vectorSearchScore"))
        );
        
        // Step 3: Execute aggregation pipeline
        List<Document> results = collection.aggregate(
            java.util.Arrays.asList(vectorSearchStage, projectStage)
        ).into(new ArrayList<>());
        
        System.out.println("Found " + results.size() + " similar movies\n");
        
        return results;
    }
    
    // Build a prompt for the LLM to act as a movie critic
    public static String buildMovieCriticPrompt(String userQuery, List<Document> movies) {
        StringBuilder prompt = new StringBuilder();
        
        // System prompt: Define the AI's role
        prompt.append("You are an expert movie critic with deep knowledge of cinema history, storytelling, and film analysis. ");
        prompt.append("Your task is to recommend the TOP 3 movies from the provided list that best match the user's query.\n\n");
        
        // User query
        prompt.append("USER QUERY: \"").append(userQuery).append("\"\n\n");
        
        // Movie candidates retrieved via vector search
        prompt.append("CANDIDATE MOVIES (retrieved via semantic search):\n\n");
        
        int index = 1;
        for (Document movie : movies) {
            prompt.append("MOVIE #").append(index).append(":\n");
            prompt.append("Title: ").append(movie.getString("title")).append("\n");
            prompt.append("Year: ").append(movie.getInteger("year", 0)).append("\n");
            
            // Genres
            @SuppressWarnings("unchecked")
            List<String> genres = (List<String>) movie.get("genres");
            if (genres != null && !genres.isEmpty()) {
                prompt.append("Genres: ").append(String.join(", ", genres)).append("\n");
            }
            
            // Plot
            String plot = movie.getString("plot");
            if (plot != null && !plot.isEmpty()) {
                prompt.append("Plot: ").append(plot).append("\n");
            }
            
            // IMDB Rating
            Document imdb = (Document) movie.get("imdb");
            if (imdb != null) {
                Double rating = imdb.getDouble("rating");
                Integer votes = imdb.getInteger("votes");
                if (rating != null) {
                    prompt.append("IMDB Rating: ").append(rating);
                    if (votes != null) {
                        prompt.append(" (").append(votes).append(" votes)");
                    }
                    prompt.append("\n");
                }
            }
            
            // Awards
            Document awards = (Document) movie.get("awards");
            if (awards != null) {
                Integer wins = awards.getInteger("wins");
                Integer nominations = awards.getInteger("nominations");
                if (wins != null || nominations != null) {
                    prompt.append("Awards: ");
                    if (wins != null && wins > 0) {
                        prompt.append(wins).append(" wins");
                    }
                    if (nominations != null && nominations > 0) {
                        if (wins != null && wins > 0) {
                            prompt.append(", ");
                        }
                        prompt.append(nominations).append(" nominations");
                    }
                    prompt.append("\n");
                }
            }
            
            // Similarity score
            Double score = movie.getDouble("score");
            if (score != null) {
                prompt.append("Semantic Match Score: ").append(String.format("%.2f%%", score * 100)).append("\n");
            }
            
            prompt.append("\n");
            index++;
        }
        
        // Instructions for the LLM
        prompt.append("INSTRUCTIONS:\n");
        prompt.append("1. Analyze all candidate movies based on:\n");
        prompt.append("   - Relevance to the user's query (semantic match)\n");
        prompt.append("   - Critical acclaim (awards won)\n");
        prompt.append("   - Audience reception (IMDB rating and votes)\n");
        prompt.append("   - Genre alignment with the query\n");
        prompt.append("2. Select the TOP 3 movies that best match the user's request\n");
        prompt.append("3. Rank them from best (#1) to third best (#3)\n");
        prompt.append("4. For each recommendation, explain:\n");
        prompt.append("   - Why it matches the user's query\n");
        prompt.append("   - What makes it stand out (awards, ratings, unique qualities)\n");
        prompt.append("   - Any notable aspects of the plot or themes\n\n");
        
        prompt.append("FORMAT YOUR RESPONSE AS:\n");
        prompt.append("#1 [Movie Title] ([Year])\n");
        prompt.append("[Your detailed explanation]\n\n");
        prompt.append("#2 [Movie Title] ([Year])\n");
        prompt.append("[Your detailed explanation]\n\n");
        prompt.append("#3 [Movie Title] ([Year])\n");
        prompt.append("[Your detailed explanation]\n");
        
        return prompt.toString();
    }
    
    // Call Ollama LLM to generate movie recommendations
    public static String generateRecommendation(String prompt) throws Exception {
        // Ollama chat API endpoint
        String ollamaUrl = "http://localhost:11434/api/generate";
        
        // Create request payload for Ollama chat
        JSONObject payload = new JSONObject();
        payload.put("model", "llama3.2");  // Using Llama 3.2 model
        payload.put("prompt", prompt);
        payload.put("stream", false);      // Get complete response at once
        
        // Send HTTP POST request
        java.net.http.HttpClient client = java.net.http.HttpClient.newHttpClient();
        java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder()
            .uri(java.net.URI.create(ollamaUrl))
            .header("Content-Type", "application/json")
            .POST(java.net.http.HttpRequest.BodyPublishers.ofString(payload.toString()))
            .build();
        
        java.net.http.HttpResponse<String> response = 
            client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
        
        // Parse response
        JSONObject jsonResponse = new JSONObject(response.body());
        String recommendation = jsonResponse.getString("response");
        
        return recommendation;
    }
    
    // Main orchestrator: process batch of movies
    public static void processBatch(int batchSize) {
        System.out.println("\n=== Starting batch processing ===");
        
        // Fetch movies
        List<Document> movies = fetchMovies(batchSize);
        
        int processed = 0;
        int success = 0;
        int skipped = 0;
        int failed = 0;
        
        for (Document movie : movies) {
            try {
                processed++;
                Object movieId = movie.get("_id");
                String title = movie.getString("title");
                String fullplot = movie.getString("fullplot");
                
                // Skip if fullplot is empty or null
                if (fullplot == null || fullplot.trim().isEmpty()) {
                    System.out.println("[SKIP] Movie " + processed + "/" + movies.size() + ": " + title + " - empty fullplot");
                    skipped++;
                    continue;
                }
                
                System.out.println("[PROCESSING] " + processed + "/" + movies.size() + ": " + title);
                
                // Generate embedding
                List<Double> embedding = generateEmbedding(fullplot);
                
                // Small delay for stability (Ollama is local, no rate limits)
                Thread.sleep(100);
                
                // Update document with embedding
                boolean updated = updateMovieWithEmbedding(movieId, embedding);
                
                if (updated) {
                    System.out.println("[SUCCESS] Embedded and saved for: " + title);
                    success++;
                } else {
                    System.out.println("[FAILED] Could not update: " + title);
                    failed++;
                }
                
            } catch (Exception e) {
                System.err.println("[ERROR] Failed to process movie: " + e.getMessage());
                failed++;
            }
        }
        
        // Print summary
        System.out.println("\n=== Batch Processing Complete ===");
        System.out.println("Total processed: " + processed);
        System.out.println("Success: " + success);
        System.out.println("Skipped: " + skipped);
        System.out.println("Failed: " + failed);
    }
    
    public static void main(String[] args) {

        // Load environment variables from .env file 
        Dotenv dotenv = Dotenv.configure().directory("/Users/saikiran/Projects/ragpoc/").ignoreIfMissing().load();

        String connectionString = dotenv.get("MONGODB_URI");

        // Validate the connection string
        if (connectionString == null || connectionString.isEmpty()) {
            System.err.println("✗ MONGODB_URI is not set in the environment variables.");
            System.exit(1);
        }

        String databaseName = "sample_mflix";
        
        try (MongoClient mongoClient = MongoClients.create(connectionString)) {
            
            // Initialize MongoDB connection
            database = mongoClient.getDatabase(databaseName);
            
            // Test MongoDB connection
            System.out.println("✓ Successfully connected to MongoDB!");
            System.out.println("✓ Database: " + databaseName);
            System.out.println("✓ Using Ollama for embeddings (local)");
            
            // // EMBEDDING GENERATION - Process 500 movies
            // processBatch(500);
            
            // // Verify results
            // MongoCollection<Document> collection = database.getCollection("movies");
            // long embeddedCount = collection.countDocuments(exists("fullplot_embedding", true));
            // System.out.println("\n=== Verification ===");
            // System.out.println("Total movies with embeddings: " + embeddedCount);
            
            // ========================================
            // RAG PIPELINE: AI-Powered Movie Recommendations
            // ========================================
            
            String userQuery = "Can you recommend best thriller movies?";
            System.out.println("\n=== RAG Movie Recommendation System ===");
            System.out.println("User Query: \"" + userQuery + "\"\n");
            
            // Step 1: Retrieve semantically similar movies (top 5 candidates)
            System.out.println("[Step 1] Retrieving similar movies using vector search...");
            List<Document> candidateMovies = searchSimilarMovies(userQuery, 5);
            
            // Step 2: Build prompt for LLM movie critic
            System.out.println("[Step 2] Building movie critic prompt...");
            String criticPrompt = buildMovieCriticPrompt(userQuery, candidateMovies);
            
            // Step 3: Generate AI recommendations using LLM
            System.out.println("[Step 3] Generating AI-powered recommendations (this may take 10-30 seconds)...\n");
            String aiRecommendation = generateRecommendation(criticPrompt);
            
            // Step 4: Display final results
            System.out.println("==============================================");
            System.out.println("    AI MOVIE CRITIC RECOMMENDATIONS");
            System.out.println("==============================================\n");
            System.out.println(aiRecommendation);
            System.out.println("\n==============================================");
            
            
            // // SIMPLE VECTOR SEARCH TEST (without RAG/LLM)
            // String testQuery = "Can you recommend best heist movies?";
            // List<Document> similarMovies = searchSimilarMovies(testQuery, 3);
            
            // // Print results
            // System.out.println("=== Top 3 Recommendations ===");
            // int rank = 1;
            // for (Document movie : similarMovies) {
            //     System.out.println(rank + ". " + movie.getString("title") + 
            //                      " (" + movie.getInteger("year", 0) + ")");
            //     System.out.println("   Score: " + String.format("%.4f", movie.getDouble("score")));
            //     System.out.println("   Plot: " + movie.getString("plot"));
            //     System.out.println();
            //     rank++;
            // }
            
        } catch (Exception e) {
            System.err.println("✗ Error: " + e.getMessage());
            e.printStackTrace();
        }
    }
}